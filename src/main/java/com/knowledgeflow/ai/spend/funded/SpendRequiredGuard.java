package com.knowledgeflow.ai.spend.funded;

import com.knowledgeflow.ai.AIProvider;
import com.knowledgeflow.ai.exception.AIConfigurationException;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Envelope global (L6): com {@code knowledgeflow.ai.spend.required=true}, a aplicação não arranca se algum fornecedor
 * registado for facturável sem passar pelo controlo financeiro. Cobre todos os fornecedores, presentes e futuros: um
 * fornecedor novo é facturável por omissão e não controlado por omissão.
 */
@Component
public class SpendRequiredGuard {

    private static final Logger log = LoggerFactory.getLogger(SpendRequiredGuard.class);

    public SpendRequiredGuard(Map<String, AIProvider> providers, SpendProperties properties) {
        check(providers, properties != null && properties.required());
    }

    static void check(Map<String, AIProvider> providers, boolean required) {
        if (!required) {
            return;
        }
        List<String> uncontrolled = providers.entrySet().stream()
                .filter(e -> e.getValue().billable() && !e.getValue().spendMetered())
                .map(Map.Entry::getKey).sorted().toList();
        if (!uncontrolled.isEmpty()) {
            throw new AIConfigurationException("knowledgeflow.ai.spend.required=true: fornecedores facturáveis sem"
                    + " controlo financeiro L6: " + uncontrolled);
        }
        log.info("L6: todos os fornecedores facturáveis registados passam pelo controlo financeiro ({})",
                providers.keySet());
    }
}
