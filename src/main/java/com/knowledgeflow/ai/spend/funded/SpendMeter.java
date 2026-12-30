package com.knowledgeflow.ai.spend.funded;

import com.knowledgeflow.ai.AIRequest;
import com.knowledgeflow.ai.AIResponse;
import com.knowledgeflow.ai.spend.SpendRefusedException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Contabiliza cada tentativa facturável (L6): reserva antes do envio, liquida ou cobra a falha depois.
 * <p>
 * <b>Estimativa da entrada.</b> Antes do envio não há contagem de tokens. A reserva usa uma <em>estimativa</em>: bytes
 * UTF-8 do texto enviado mais uma margem fixa por pedido. Não é um limite provado da contabilização do fornecedor. O
 * tecto rígido não depende dela: a autoridade exige uma margem que cobre o pior caso absoluto (janela de contexto +
 * {@code max_tokens}) de todas as tentativas em simultâneo, uma liquidação acima do reservado dispara o envelope, e um
 * custo desconhecido é cobrado pelo pior caso absoluto.
 * <p>
 * <b>Falhas.</b> Se a reserva for recusada, o pedido não é enviado. Se o envio falhar, ou o fornecedor não reportar o
 * consumo, a tentativa fica cobrada pelo pior caso absoluto. Se a liquidação não chegar à autoridade, a reserva fica por liquidar e continua a contar pelo valor
 * reservado: o tecto nunca fica exposto.
 */
public class SpendMeter implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SpendMeter.class);

    /** Margem por pedido para a estrutura da mensagem (papéis, delimitadores). */
    static final int REQUEST_OVERHEAD_TOKENS = 64;

    private final SpendAuthority authority;
    private final AutoCloseable resources;

    public SpendMeter(SpendAuthority authority) {
        this(authority, null);
    }

    public SpendMeter(SpendAuthority authority, AutoCloseable resources) {
        this.authority = Objects.requireNonNull(authority);
        this.resources = resources;
    }

    @Override
    public void close() throws Exception {
        if (resources != null) {
            resources.close();
        }
    }

    public SpendAuthority authority() {
        return authority;
    }

    /** Limite superior dos tokens de entrada do pedido, tal como enviado (system + mensagem). */
    public static int maxInputTokens(String system, String userMessage) {
        long bytes = bytes(system) + bytes(userMessage);
        long bound = bytes + REQUEST_OVERHEAD_TOKENS;
        return bound > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) bound;
    }

    private static long bytes(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Resultado de uma tentativa tal como reportado pelo fornecedor. Contagens nulas = fornecedor não reportou o
     * consumo: a tentativa fica cobrada pelo valor reservado.
     */
    public record Metered(AIResponse response, Long inputTokens, Long outputTokens, String modelReported) {}

    /**
     * Uma tentativa contabilizada.
     *
     * @param attempt envio efectivo ao fornecedor (uma tentativa, sem repetições)
     * @throws SpendRefusedException se a autoridade recusar a reserva; nada é enviado
     */
    public AIResponse attempt(String provider, String model, AIRequest request, String system, int maxOutputTokens,
            Supplier<Metered> attempt) {
        String purpose = purpose(request);
        SpendAuthority.Reservation r = authority.reserve(provider, model,
                maxInputTokens(system, request.userMessage()), maxOutputTokens, purpose);
        Metered result;
        try {
            result = attempt.get();
        } catch (RuntimeException e) {
            try {
                authority.fail(r, e.getClass().getSimpleName());
            } catch (RuntimeException failError) {
                log.error("L6: falha não registada na autoridade (reserva {} fica por liquidar): {}", r.id(),
                        failError.getMessage());
            }
            throw e;
        }
        try {
            if (result.inputTokens() == null || result.outputTokens() == null) {
                authority.fail(r, "fornecedor não reportou o consumo");
            } else {
                authority.settle(r, result.inputTokens(), result.outputTokens(), result.modelReported());
            }
        } catch (RuntimeException settleError) {
            log.error("L6: liquidação não registada (reserva {} fica por liquidar pelo valor reservado): {}", r.id(),
                    settleError.getMessage());
        }
        return result.response();
    }

    private static String purpose(AIRequest request) {
        String p = request.taskType() == null ? "UNSPECIFIED" : request.taskType().name();
        String cid = org.slf4j.MDC.get(com.knowledgeflow.common.web.CorrelationIdFilter.MDC_KEY);
        return cid == null ? p : p + " cid=" + cid;
    }
}
