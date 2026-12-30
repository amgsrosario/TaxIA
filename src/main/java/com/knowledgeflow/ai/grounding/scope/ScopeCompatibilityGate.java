package com.knowledgeflow.ai.grounding.scope;

import com.knowledgeflow.knowledge.enums.ApplicabilityMarker;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Regras de contradição de âmbito (M4-SCOPE). Não prova que a Q&amp;A responde à pergunta; só rejeita
 * quando a pergunta contradiz explicitamente o âmbito da candidata. Silêncio numa dimensão — de
 * qualquer dos lados — nunca é contradição.
 *
 * <ul>
 *   <li>Exclusão expressa (KF-DEMO-PARCEIRO I1): a pergunta exclui um imposto da candidata ("não é
 *       IRC") → {@code DOMAIN_EXCLUDED_BY_QUESTION}, mesmo que a candidata tenha outros impostos.</li>
 *   <li>Imposto: ambos indicam imposto(s) e não há nenhum em comum → {@code DOMAIN_MISMATCH}
 *       (uma pergunta sobre vários impostos passa se um deles for o da candidata).</li>
 *   <li>Categoria: ambos indicam categoria(s) e a candidata não cobre todas as da pergunta →
 *       {@code CATEGORY_NOT_COVERED} (pensão + salário não cabe numa Q&amp;A só de pensões). É a
 *       regra mais estrita: uma categoria mencionada de passagem também conta, por isso o dicionário
 *       só reconhece categorias pelo rendimento, nunca pela pessoa ("reformado", "pensionista").</li>
 *   <li>Operação: ambos indicam operação(ões) e não há nenhuma em comum →
 *       {@code OPERATION_MISMATCH}.</li>
 *   <li>Aplicabilidade (M4-SCOPE-V2): a pergunta tem um marcador que a Q&amp;A declara como exclusão
 *       efectiva → {@code APPLICABILITY_EXCLUDED}. Sem marcador ou sem exclusões, nada muda.</li>
 *   <li>Contexto obrigatório (ADR-009): a Q&amp;A exige um marcador que a pergunta não mostra →
 *       {@code APPLICABILITY_CONTEXT_MISSING}. É a única regra em que o silêncio da pergunta rejeita:
 *       só existe quando a Q&amp;A a declara.</li>
 * </ul>
 */
@Component
public class ScopeCompatibilityGate {

    public ScopeDecision decide(FiscalScope query, FiscalScope candidate) {
        // I1: um imposto expressamente excluído pela pergunta rejeita a candidata que o tenha entre os
        // seus, também quando a candidata tem outros impostos (regra conservadora: só pode rejeitar).
        if (candidate.domains().stream().anyMatch(query.excludedDomains()::contains)) {
            return ScopeDecision.reject(ScopeReason.DOMAIN_EXCLUDED_BY_QUESTION);
        }
        if (!query.domains().isEmpty() && !candidate.domains().isEmpty()
                && query.domains().stream().noneMatch(candidate.domains()::contains)) {
            return ScopeDecision.reject(ScopeReason.DOMAIN_MISMATCH);
        }
        if (!query.incomeCategories().isEmpty() && !candidate.incomeCategories().isEmpty()
                && !candidate.incomeCategories().containsAll(query.incomeCategories())) {
            return ScopeDecision.reject(ScopeReason.CATEGORY_NOT_COVERED);
        }
        if (!query.operations().isEmpty() && !candidate.operations().isEmpty()
                && query.operations().stream().noneMatch(candidate.operations()::contains)) {
            return ScopeDecision.reject(ScopeReason.OPERATION_MISMATCH);
        }
        return ScopeDecision.allow(ScopeReason.NO_CONTRADICTION);
    }

    /**
     * Contradições v1 primeiro (imposto, categoria, operação); depois as exclusões de aplicabilidade;
     * por fim o contexto obrigatório (ADR-009): todos os marcadores exigidos têm de estar na pergunta.
     */
    public ScopeDecision decide(FiscalScope query, Set<ApplicabilityMarker> queryMarkers, CandidateScope candidate) {
        return decide(query, queryMarkers, queryMarkers, candidate);
    }

    /**
     * Como {@link #decide(FiscalScope, Set, CandidateScope)}, com os marcadores afirmados para o
     * contexto obrigatório (sem os negados na pergunta) e os presentes para as exclusões.
     */
    public ScopeDecision decide(FiscalScope query, Set<ApplicabilityMarker> queryMarkers,
            Set<ApplicabilityMarker> affirmedMarkers, CandidateScope candidate) {
        ScopeDecision v1 = decide(query, candidate.scope());
        if (!v1.allowed()) {
            return v1;
        }
        if (queryMarkers.stream().anyMatch(candidate.exclusions()::contains)) {
            return ScopeDecision.reject(ScopeReason.APPLICABILITY_EXCLUDED);
        }
        if (!affirmedMarkers.containsAll(candidate.requiredContext())) {
            return ScopeDecision.reject(ScopeReason.APPLICABILITY_CONTEXT_MISSING);
        }
        return v1;
    }
}
