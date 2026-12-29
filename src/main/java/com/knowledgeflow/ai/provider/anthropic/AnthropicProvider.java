package com.knowledgeflow.ai.provider.anthropic;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.knowledgeflow.ai.AIHttpProperties;
import com.knowledgeflow.ai.AIProperties;
import com.knowledgeflow.ai.AIProvider;
import com.knowledgeflow.ai.AIRequest;
import com.knowledgeflow.ai.AIResponse;
import com.knowledgeflow.ai.exception.AIAuthenticationException;
import com.knowledgeflow.ai.exception.AIConfigurationException;
import com.knowledgeflow.ai.exception.AIInvalidResponseException;
import com.knowledgeflow.ai.exception.AIProviderException;
import com.knowledgeflow.ai.exception.AIRateLimitException;
import com.knowledgeflow.ai.exception.AITimeoutException;
import com.knowledgeflow.ai.exception.AIUnavailableException;
import com.knowledgeflow.common.resilience.TransientRetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.List;

@Component("anthropic")
@ConditionalOnProperty(prefix = "knowledgeflow.ai.providers.anthropic", name = "enabled", havingValue = "true")
public class AnthropicProvider implements AIProvider {

    private static final Logger log = LoggerFactory.getLogger(AnthropicProvider.class);

    static final String PROVIDER_ID = "anthropic";
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final String API_URL = "https://api.anthropic.com/v1/messages";

    private final RestClient restClient;
    private final String model;
    private final int maxTokens;
    private final int retryMaxAttempts;
    private final java.time.Duration retryBackoff;
    /** L6: contador financeiro de cada tentativa; nulo = sem controlo financeiro (comportamento anterior). */
    private final com.knowledgeflow.ai.spend.funded.SpendMeter spendMeter;

    public AnthropicProvider(AIProperties properties, AIHttpProperties httpProperties) {
        this(properties, httpProperties, null, false);
    }

    /**
     * @param spendMeter    controlo financeiro L6 (pode ser nulo)
     * @param spendRequired {@code knowledgeflow.ai.spend.required}: sem controlo financeiro, o fornecedor não arranca
     */
    @org.springframework.beans.factory.annotation.Autowired
    public AnthropicProvider(AIProperties properties, AIHttpProperties httpProperties,
            org.springframework.beans.factory.ObjectProvider<com.knowledgeflow.ai.spend.funded.SpendMeter> spendMeter,
            com.knowledgeflow.ai.spend.funded.SpendProperties spendProperties) {
        this(properties, httpProperties, spendMeter.getIfAvailable(),
                spendProperties != null && spendProperties.required());
    }

    public AnthropicProvider(AIProperties properties, AIHttpProperties httpProperties,
            com.knowledgeflow.ai.spend.funded.SpendMeter spendMeter, boolean spendRequired) {
        if (spendRequired && spendMeter == null) {
            throw new AIConfigurationException(
                    "knowledgeflow.ai.spend.required=true mas não há autoridade financeira L6 configurada");
        }
        this.spendMeter = spendMeter;
        AIProperties.ProviderConfig config = properties.providers() != null
                ? properties.providers().get(PROVIDER_ID)
                : null;
        if (config == null) {
            throw new AIConfigurationException("Anthropic provider configuration not found under knowledgeflow.ai.providers.anthropic");
        }
        if (config.apiKey() == null || config.apiKey().isBlank()) {
            throw new AIConfigurationException("ANTHROPIC_API_KEY is required but not set");
        }
        if (config.model() == null || config.model().isBlank()) {
            throw new AIConfigurationException("knowledgeflow.ai.providers.anthropic.model is required but not set");
        }
        this.model = config.model();
        this.maxTokens = config.maxTokens() != null ? config.maxTokens() : 1024;

        AIHttpProperties.ClientTimeouts timeouts = httpProperties.anthropicOrDefault();
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout((int) timeouts.connectTimeoutOrDefault().toMillis());
        requestFactory.setReadTimeout((int) timeouts.readTimeoutOrDefault().toMillis());
        this.retryMaxAttempts = httpProperties.retryOrDefault().maxAttemptsOrDefault();
        this.retryBackoff = httpProperties.retryOrDefault().backoffOrDefault();

        this.restClient = RestClient.builder()
                .baseUrl(API_URL)
                .requestFactory(requestFactory)
                .requestInterceptor(new com.knowledgeflow.common.web.CorrelationIdPropagation())
                .defaultHeader("x-api-key", config.apiKey())
                .defaultHeader("anthropic-version", ANTHROPIC_VERSION)
                .defaultHeader("content-type", MediaType.APPLICATION_JSON_VALUE)
                .build();
        log.info("AnthropicProvider initialized — model: {}, connectTimeout: {}ms, readTimeout: {}ms, retryMaxAttempts: {}",
                this.model, timeouts.connectTimeoutOrDefault().toMillis(),
                timeouts.readTimeoutOrDefault().toMillis(), this.retryMaxAttempts);
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    @Override
    public AIResponse generate(AIRequest request) {
        // Retry policy: only transient failures (timeout, 429, 5xx, transport).
        // Authentication errors, 4xx and malformed responses are never retried.
        return TransientRetry.call("anthropic.generate", retryMaxAttempts, retryBackoff,
                e -> e instanceof AITimeoutException
                        || e instanceof AIRateLimitException
                        || e instanceof AIUnavailableException,
                () -> meteredAttempt(request));
    }

    /** Uma tentativa; com o L6, reservada antes do envio e liquidada depois (cada repetição é uma nova reserva). */
    private AIResponse meteredAttempt(AIRequest request) {
        if (spendMeter == null) {
            return doGenerate(request).response();
        }
        return spendMeter.attempt(PROVIDER_ID, model, request, normalizeSystemPrompt(request.systemPrompt()),
                maxTokens, () -> doGenerate(request));
    }

    @Override
    public boolean spendMetered() {
        return spendMeter != null;
    }

    @Override
    public String model() {
        return model;
    }

    @Override
    public int maxOutputTokens() {
        return maxTokens;
    }

    private com.knowledgeflow.ai.spend.funded.SpendMeter.Metered doGenerate(AIRequest request) {
        // Domain-neutral: transmit the caller's system prompt when present; inject nothing when
        // absent. The provider carries no domain (fiscal) persona of its own.
        String system = normalizeSystemPrompt(request.systemPrompt());
        var body = new MessagesRequest(
                model,
                maxTokens,
                system,
                List.of(new Message("user", request.userMessage()))
        );

        long start = System.currentTimeMillis();
        try {
            MessagesResponse response = restClient.post()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .onStatus(status -> status.value() == 401,
                            (req, res) -> {
                                throw new AIAuthenticationException("Anthropic authentication failed — check ANTHROPIC_API_KEY");
                            })
                    .onStatus(status -> status.value() == 429,
                            (req, res) -> {
                                throw new AIRateLimitException("Anthropic rate limit exceeded");
                            })
                    .onStatus(status -> status.value() == 500 || status.value() == 502
                            || status.value() == 503 || status.value() == 504,
                            (req, res) -> {
                                throw new AIUnavailableException("Anthropic service temporarily unavailable: " + res.getStatusCode());
                            })
                    .onStatus(status -> status.is4xxClientError() || status.is5xxServerError(),
                            (req, res) -> {
                                log.error("Anthropic API error — status: {}", res.getStatusCode());
                                throw new AIProviderException("Anthropic API error: " + res.getStatusCode());
                            })
                    .body(MessagesResponse.class);

            if (response == null || response.content() == null || response.content().isEmpty()) {
                throw new AIInvalidResponseException("Empty or null response from Anthropic API");
            }

            String content = response.content().get(0).text();
            int inputTokens = response.usage() != null ? response.usage().inputTokens() : 0;
            int outputTokens = response.usage() != null ? response.usage().outputTokens() : 0;
            long duration = System.currentTimeMillis() - start;

            log.debug("Anthropic response — model: {}, tokens in/out: {}/{}, duration: {}ms",
                    model, inputTokens, outputTokens, duration);

            AIResponse aiResponse = new AIResponse(PROVIDER_ID, model, content, inputTokens, outputTokens, duration);
            return new com.knowledgeflow.ai.spend.funded.SpendMeter.Metered(aiResponse,
                    response.usage() != null ? (long) response.usage().inputTokens() : null,
                    response.usage() != null ? (long) response.usage().outputTokens() : null,
                    response.model());

        } catch (AIProviderException e) {
            throw e;
        } catch (ResourceAccessException e) {
            if (isTimeoutCause(e)) {
                log.error("Anthropic request timed out — {}", e.getMessage());
                throw new AITimeoutException("Anthropic request timed out", e);
            }
            log.error("Anthropic transport error — {}", e.getMessage());
            throw new AIUnavailableException("Anthropic service unreachable", e);
        } catch (Exception e) {
            log.error("Unexpected error calling Anthropic API", e);
            throw new AIProviderException("Unexpected error calling Anthropic API", e);
        }
    }

    // Blank/absent system prompt → null, so the "system" field is omitted from the request body
    // (JsonInclude.NON_NULL) and no domain persona is injected by the provider.
    private static String normalizeSystemPrompt(String systemPrompt) {
        return (systemPrompt != null && !systemPrompt.isBlank()) ? systemPrompt : null;
    }

    // Traverse the cause chain to distinguish real timeouts from other transport failures.
    private static boolean isTimeoutCause(Throwable t) {
        while (t != null) {
            if (t instanceof SocketTimeoutException || t instanceof HttpTimeoutException) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    // ── DTOs ─────────────────────────────────────────────────────────────────

    record MessagesRequest(
            String model,
            @JsonProperty("max_tokens") int maxTokens,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String system,
            List<Message> messages
    ) {}

    record Message(String role, String content) {}

    record MessagesResponse(
            String id,
            String model,
            List<ContentBlock> content,
            Usage usage
    ) {}

    record ContentBlock(String type, String text) {}

    record Usage(
            @JsonProperty("input_tokens") int inputTokens,
            @JsonProperty("output_tokens") int outputTokens
    ) {}
}
