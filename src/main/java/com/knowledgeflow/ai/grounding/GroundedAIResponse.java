package com.knowledgeflow.ai.grounding;

import java.util.List;

public record GroundedAIResponse(
        String answer,
        AnswerSupportStatus supportStatus,
        String supportReason,
        List<AnswerSource> sources,
        List<String> missingInformation,
        List<String> limitations,
        boolean requiresHumanValidation,
        String validationMessage,
        boolean providerCalled,
        boolean responseRejected,
        String rejectionReason,
        int unsupportedClaimsCount,
        String provider,
        String model,
        int inputTokens,
        int outputTokens,
        long durationMillis,
        // M4B (ADR-007): fundamentos efectivamente usados (após relevância e gate de âmbito), sem
        // deduplicação; vazio quando o provider não foi chamado ou a resposta foi rejeitada.
        List<GroundingFoundation> foundations,
        // I2 (KF-DEMO-PARCEIRO): corpo composto só por unidades validadas reproduzidas literalmente,
        // seleccionadas automaticamente; a cobertura integral da pergunta não é demonstrada.
        boolean literalComposition
) {

    /** Compatibilidade: respostas fora da composição governada. */
    public GroundedAIResponse(String answer, AnswerSupportStatus supportStatus, String supportReason,
            List<AnswerSource> sources, List<String> missingInformation, List<String> limitations,
            boolean requiresHumanValidation, String validationMessage, boolean providerCalled,
            boolean responseRejected, String rejectionReason, int unsupportedClaimsCount, String provider,
            String model, int inputTokens, int outputTokens, long durationMillis,
            List<GroundingFoundation> foundations) {
        this(answer, supportStatus, supportReason, sources, missingInformation, limitations,
                requiresHumanValidation, validationMessage, providerCalled, responseRejected, rejectionReason,
                unsupportedClaimsCount, provider, model, inputTokens, outputTokens, durationMillis, foundations,
                false);
    }
}
