package com.knowledgeflow.ai.spend.funded;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuração do controlo financeiro L6 ({@code knowledgeflow.ai.spend}).
 *
 * @param enabled    liga a autoridade financeira (base dedicada) e o contador por tentativa
 * @param required   o fornecedor facturável recusa arrancar sem autoridade (ambiente experimental KF-DEMO-01)
 * @param url        JDBC da base financeira dedicada
 * @param username   papel da aplicação ({@code kf_fin_app}); a palavra-passe vem só do ambiente
 * @param password   palavra-passe do papel; nunca registada
 * @param database   nome esperado da base (verificado em cada operação)
 * @param envelope   envelope esperado (verificado em cada operação)
 * @param capUsd     tecto exacto esperado do envelope (verificado em cada operação)
 */
@ConfigurationProperties(prefix = "knowledgeflow.ai.spend")
public record SpendProperties(boolean enabled, boolean required, String url, String username, String password,
        String database, String envelope, java.math.BigDecimal capUsd) {

    @Override
    public String toString() {
        return "SpendProperties[enabled=" + enabled + ", required=" + required + ", url=" + url + ", username="
                + username + ", database=" + database + ", envelope=" + envelope + ", capUsd=" + capUsd + "]";
    }
}
