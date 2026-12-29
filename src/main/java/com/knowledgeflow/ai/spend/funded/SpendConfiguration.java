package com.knowledgeflow.ai.spend.funded;

import com.knowledgeflow.ai.exception.AIConfigurationException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Liga o L6 quando {@code knowledgeflow.ai.spend.enabled=true}. A base financeira não é a da aplicação: pool próprio,
 * sem participação nas transacções da aplicação. Sem ligação no arranque: a primeira operação verifica a identidade.
 */
@Configuration
@EnableConfigurationProperties(SpendProperties.class)
public class SpendConfiguration {

    /**
     * O pool financeiro não é exposto como bean {@code DataSource}: um segundo {@code DataSource} no contexto
     * desligaria a configuração automática da base da aplicação. Fecha com o {@link SpendMeter}.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "knowledgeflow.ai.spend", name = "enabled", havingValue = "true")
    SpendMeter spendMeter(SpendProperties p) {
        HikariDataSource ds = financePool(p);
        return new SpendMeter(new JdbcSpendAuthority(ds, new SpendAuthority.Identity(p.database(), p.envelope(),
                p.capUsd())),
                ds);
    }

    static HikariDataSource financePool(SpendProperties p) {
        if (blank(p.url()) || blank(p.username()) || blank(p.password()) || blank(p.database())
                || blank(p.envelope()) || p.capUsd() == null || p.capUsd().signum() <= 0) {
            throw new AIConfigurationException("knowledgeflow.ai.spend: url, username, password, database, envelope e cap-usd"
                    + " são obrigatórios com enabled=true");
        }
        HikariConfig c = new HikariConfig();
        c.setPoolName("kf-l6-finance");
        c.setJdbcUrl(p.url());
        c.setUsername(p.username());
        c.setPassword(p.password());
        c.setMaximumPoolSize(4);
        c.setMinimumIdle(0);
        c.setConnectionTimeout(3_000);
        c.setInitializationFailTimeout(-1);
        return new HikariDataSource(c);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
