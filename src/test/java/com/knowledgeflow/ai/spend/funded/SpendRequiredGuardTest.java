package com.knowledgeflow.ai.spend.funded;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.knowledgeflow.ai.AIProvider;
import com.knowledgeflow.ai.AIRequest;
import com.knowledgeflow.ai.AIResponse;
import com.knowledgeflow.ai.exception.AIConfigurationException;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SpendRequiredGuardTest {

    record P(String providerId, boolean billable, boolean spendMetered) implements AIProvider {
        public AIResponse generate(AIRequest request) { throw new AssertionError("não deve enviar"); }
    }

    @Test
    void requiredRecusaFornecedorFacturavelSemControlo() {
        // Ex.: OpenAI activado ao lado do Anthropic controlado.
        assertThatThrownBy(() -> SpendRequiredGuard.check(Map.of(
                "anthropic", new P("anthropic", true, true),
                "openai", new P("openai", true, false)), true))
                .isInstanceOf(AIConfigurationException.class)
                .hasMessageContaining("openai");
    }

    @Test
    void requiredAceitaControladosENaoFacturaveis() {
        assertThatCode(() -> SpendRequiredGuard.check(Map.of(
                "anthropic", new P("anthropic", true, true),
                "stub", new P("stub", false, false)), true)).doesNotThrowAnyException();
    }

    @Test
    void semRequiredComportamentoAnteriorInalterado() {
        assertThatCode(() -> SpendRequiredGuard.check(Map.of("openai", new P("openai", true, false)), false))
                .doesNotThrowAnyException();
    }

    @Test
    void fornecedorNovoEFacturavelENaoControladoPorOmissao() {
        AIProvider novo = new AIProvider() {
            public String providerId() { return "novo"; }
            public AIResponse generate(AIRequest r) { throw new AssertionError(); }
        };
        assertThatThrownBy(() -> SpendRequiredGuard.check(Map.of("novo", novo), true))
                .isInstanceOf(AIConfigurationException.class);
    }
}
