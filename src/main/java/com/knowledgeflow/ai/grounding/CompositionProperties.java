package com.knowledgeflow.ai.grounding;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Modo de composição (KF-DEMO-PARCEIRO I2): {@code legacy} (por omissão, a resposta redigida pelo modelo) ou
 * {@code governed} (o modelo classifica as unidades autorizadas e o KnowledgeFlow publica-as completas).
 * {@code minimumScore} é o limiar mínimo de recuperação do modo {@code governed}: abaixo dele não há chamada.
 */
@ConfigurationProperties(prefix = "knowledgeflow.grounding.composition")
public record CompositionProperties(String mode, Double minimumScore) {

    public boolean governed() {
        return "governed".equalsIgnoreCase(mode == null ? "" : mode.strip());
    }

    public static CompositionProperties legacy() {
        return new CompositionProperties("legacy", null);
    }
}
