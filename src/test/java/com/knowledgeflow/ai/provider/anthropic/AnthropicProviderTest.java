package com.knowledgeflow.ai.provider.anthropic;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgeflow.ai.AIHttpProperties;
import com.knowledgeflow.ai.AIProperties;
import com.knowledgeflow.ai.exception.AIConfigurationException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnthropicProviderTest {

    private static AIProperties propsWithAnthropicConfig(String apiKey, String model) {
        return new AIProperties("anthropic", Map.of(
                "anthropic", new AIProperties.ProviderConfig(true, apiKey, model, 1024)
        ));
    }

    private static AIHttpProperties httpProps() {
        return new AIHttpProperties(null, null,
                new AIHttpProperties.Retry(1, Duration.ZERO));
    }

    // ── Cenário B: enabled=true, API key ausente ──────────────────────────────

    @Test
    void constructorThrowsWhenApiKeyIsBlank() {
        assertThatThrownBy(() -> new AnthropicProvider(
                propsWithAnthropicConfig("", "claude-haiku-4-5-20251001"), httpProps()))
                .isInstanceOf(AIConfigurationException.class)
                .hasMessageContaining("ANTHROPIC_API_KEY");
    }

    @Test
    void constructorThrowsWhenApiKeyIsNull() {
        assertThatThrownBy(() -> new AnthropicProvider(
                propsWithAnthropicConfig(null, "claude-haiku-4-5-20251001"), httpProps()))
                .isInstanceOf(AIConfigurationException.class)
                .hasMessageContaining("ANTHROPIC_API_KEY");
    }

    @Test
    void constructorThrowsWhenApiKeyIsWhitespaceOnly() {
        assertThatThrownBy(() -> new AnthropicProvider(
                propsWithAnthropicConfig("   ", "claude-haiku-4-5-20251001"), httpProps()))
                .isInstanceOf(AIConfigurationException.class)
                .hasMessageContaining("ANTHROPIC_API_KEY");
    }

    // ── Modelo não configurado ────────────────────────────────────────────────

    @Test
    void constructorThrowsWhenModelIsBlank() {
        assertThatThrownBy(() -> new AnthropicProvider(
                propsWithAnthropicConfig("sk-ant-key", ""), httpProps()))
                .isInstanceOf(AIConfigurationException.class)
                .hasMessageContaining("model");
    }

    // ── Secção de configuração ausente ────────────────────────────────────────

    @Test
    void constructorThrowsWhenAnthropicConfigSectionIsMissing() {
        AIProperties props = new AIProperties("anthropic", Map.of());

        assertThatThrownBy(() -> new AnthropicProvider(props, httpProps()))
                .isInstanceOf(AIConfigurationException.class);
    }

    @Test
    void constructorThrowsWhenProvidersMapIsNull() {
        AIProperties props = new AIProperties("anthropic", null);

        assertThatThrownBy(() -> new AnthropicProvider(props, httpProps()))
                .isInstanceOf(AIConfigurationException.class);
    }

    // ── L6: controlo financeiro ───────────────────────────────────────────────

    @Test
    void spendRequiredWithoutAuthorityRefusesToStart() {
        assertThatThrownBy(() -> new AnthropicProvider(
                propsWithAnthropicConfig("sk-ant-key", "claude-haiku-4-5-20251001"), httpProps(), null, true))
                .isInstanceOf(AIConfigurationException.class)
                .hasMessageContaining("L6");
    }

    @Test
    void refusedReservationSendsNothing() {
        java.util.concurrent.atomic.AtomicInteger reserves = new java.util.concurrent.atomic.AtomicInteger();
        var authority = new com.knowledgeflow.ai.spend.funded.SpendAuthority() {
            public Identity expectedIdentity() { return new Identity("db", "env", java.math.BigDecimal.TEN); }
            public Reservation reserve(String p, String m, int in, int out, String purpose) {
                reserves.incrementAndGet();
                throw new com.knowledgeflow.ai.spend.SpendRefusedException("KF_FIN_CAP");
            }
            public java.math.BigDecimal settle(Reservation r, long i, long o, String m) { throw new AssertionError(); }
            public java.math.BigDecimal fail(Reservation r, String d) { throw new AssertionError(); }
            public Status status() { throw new AssertionError(); }
        };
        var provider = new AnthropicProvider(propsWithAnthropicConfig("sk-ant-key", "claude-haiku-4-5-20251001"),
                httpProps(), new com.knowledgeflow.ai.spend.funded.SpendMeter(authority), true);

        assertThatThrownBy(() -> provider.generate(new com.knowledgeflow.ai.AIRequest("Pergunta")))
                .isInstanceOf(com.knowledgeflow.ai.spend.SpendRefusedException.class);
        // Uma só reserva: a recusa não é transitória, não há repetição nem envio.
        org.assertj.core.api.Assertions.assertThat(reserves.get()).isEqualTo(1);
    }

    // ── F1.1: provider é neutro de domínio ────────────────────────────────────

    @Test
    void requestOmitsSystemFieldWhenNull() throws Exception {
        // Domain-neutral: with no system prompt, the "system" field must be omitted entirely.
        var body = new AnthropicProvider.MessagesRequest(
                "claude-haiku-4-5-20251001", 1024, null,
                List.of(new AnthropicProvider.Message("user", "Pergunta")));

        String json = new ObjectMapper().writeValueAsString(body);

        assertThat(json).doesNotContain("system");
        assertThat(json).doesNotContain("direito fiscal");
    }

    @Test
    void requestIncludesSystemFieldWhenPresent() throws Exception {
        // When the caller supplies a system prompt, it is transmitted verbatim.
        var body = new AnthropicProvider.MessagesRequest(
                "claude-haiku-4-5-20251001", 1024, "Instrução do chamador",
                List.of(new AnthropicProvider.Message("user", "Pergunta")));

        String json = new ObjectMapper().writeValueAsString(body);

        assertThat(json).contains("\"system\":\"Instrução do chamador\"");
    }
}
