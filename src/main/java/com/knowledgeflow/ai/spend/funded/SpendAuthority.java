package com.knowledgeflow.ai.spend.funded;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Autoridade financeira L6 de um envelope (KF-DEMO-01). Cada tentativa facturável é reservada antes do envio pelo custo
 * máximo admissível e depois liquidada com os tokens reportados pelo fornecedor, ou cobrada pelo valor reservado em
 * caso de falha. O tecto, os limites e os preços estão na autoridade, fora do alcance da aplicação.
 * <p>
 * Qualquer recusa ou indisponibilidade da autoridade é {@link com.knowledgeflow.ai.spend.SpendRefusedException}: o
 * pedido não é enviado.
 */
public interface SpendAuthority {

    record Reservation(UUID id, String provider, String model, int maxInputTokens, int maxOutputTokens,
            BigDecimal reservedUsd, String purpose) {}

    record Status(BigDecimal capUsd, BigDecimal committedUsd, BigDecimal availableUsd, BigDecimal settledUsd,
            int unsettledReservations, BigDecimal unsettledUsd, BigDecimal failedUsd, int requests, int maxRequests,
            String trippedReason) {}

    /** Identificação da autoridade (base, envelope e tecto exacto) verificada em cada operação. */
    record Identity(String database, String envelopeId, BigDecimal capUsd) {}

    Identity expectedIdentity();

    Reservation reserve(String provider, String model, int maxInputTokens, int maxOutputTokens, String purpose);

    /** Liquidação com os tokens do fornecedor; devolve o custo real calculado pela autoridade. */
    BigDecimal settle(Reservation reservation, long inputTokens, long outputTokens, String modelReported);

    /** Tentativa falhada: cobrada pelo valor reservado até reconciliação. */
    BigDecimal fail(Reservation reservation, String detail);

    Status status();
}
