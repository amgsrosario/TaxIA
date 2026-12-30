package com.knowledgeflow.ai.grounding.scope;

/** Motivo de uma {@link ScopeDecision}. */
public enum ScopeReason {
    /** Sem contradição explícita entre a pergunta e a Q&amp;A. */
    NO_CONTRADICTION,
    /** Candidato sem Q&amp;A de origem (caso DOCUMENT): fora do âmbito do gate, mantido. */
    NOT_APPLICABLE,
    /** Impostos sem intersecção. */
    DOMAIN_MISMATCH,
    /** A Q&amp;A pertence a um imposto que a pergunta exclui expressamente (KF-DEMO-PARCEIRO I1). */
    DOMAIN_EXCLUDED_BY_QUESTION,
    /** Categoria(s) de rendimentos da pergunta não cobertas pela Q&amp;A. */
    CATEGORY_NOT_COVERED,
    /** Operações sem intersecção. */
    OPERATION_MISMATCH,
    /** A pergunta tem um marcador que a Q&amp;A declara expressamente não cobrir (ADR-004). */
    APPLICABILITY_EXCLUDED,
    /** A Q&amp;A exige um contexto que a pergunta não mostra (contexto obrigatório, ADR-009). */
    APPLICABILITY_CONTEXT_MISSING,
    /** Falha técnica (classificação, carregamento, metadata em falta ou regra de aplicabilidade inválida): rejeitado por segurança. */
    TECHNICAL_FAILURE
}
