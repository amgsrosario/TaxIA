package com.knowledgeflow.ai.spend.funded;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * As variáveis KF_SPEND_* do ambiente experimental têm de chegar a {@link SpendProperties} pelo application.yml real.
 * Até 30/12/2026 o bloco estava em knowledgeflow.spend, fora do prefixo knowledgeflow.ai.spend: o L6 ficava
 * desligado sem erro, e o backend real fez chamadas pagas sem medição.
 */
class SpendPropertiesBindingTest {

    private static SpendProperties bind(Map<String, Object> env) throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("env", env));
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        return Binder.get(environment).bind("knowledgeflow.ai.spend", SpendProperties.class)
                .orElseThrow(() -> new AssertionError("knowledgeflow.ai.spend não definido no application.yml"));
    }

    @Test
    void experimentalEnvironmentVariablesEnableAndRequireTheAuthority() throws Exception {
        SpendProperties p = bind(Map.of("KF_SPEND_ENABLED", "true", "KF_SPEND_REQUIRED", "true",
                "KF_SPEND_URL", "jdbc:postgresql://127.0.0.1:15434/kf_demo01_finance",
                "KF_SPEND_PASSWORD", "x", "KF_SPEND_CAP_USD", "40.00"));
        assertThat(p.enabled()).isTrue();
        assertThat(p.required()).isTrue();
        assertThat(p.url()).isEqualTo("jdbc:postgresql://127.0.0.1:15434/kf_demo01_finance");
        assertThat(p.username()).isEqualTo("kf_fin_app");
        assertThat(p.database()).isEqualTo("kf_demo01_finance");
        assertThat(p.envelope()).isEqualTo("KF-DEMO-01");
        assertThat(p.capUsd()).isEqualByComparingTo(new BigDecimal("40.00"));
    }

    @Test
    void offByDefault() throws Exception {
        SpendProperties p = bind(Map.of());
        assertThat(p.enabled()).isFalse();
        assertThat(p.required()).isFalse();
    }
}
