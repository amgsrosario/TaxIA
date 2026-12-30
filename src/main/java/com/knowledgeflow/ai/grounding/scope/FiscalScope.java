package com.knowledgeflow.ai.grounding.scope;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * Âmbito fiscal detectado num texto (pergunta do utilizador ou Q&amp;A candidata) — M4-SCOPE.
 *
 * <p>Um conjunto vazio numa dimensão significa "o texto não diz nada" (silêncio), nunca
 * "incompatível": o {@link ScopeCompatibilityGate} só rejeita por contradição explícita.
 */
public record FiscalScope(
        Set<TaxDomain> domains,
        Set<IncomeCategory> incomeCategories,
        Set<FiscalOperation> operations,
        Set<TaxDomain> excludedDomains
) {

    /**
     * {@code excludedDomains}: impostos que a pergunta exclui expressamente ("não é IRC", "sem ser
     * IRC", "fora do IRC") — KF-DEMO-PARCEIRO I1. Nunca estão também em {@code domains}. A dúvida, a
     * comparação e a referência contextual não são exclusão. Vazio para as Q&amp;A candidatas.
     */
    public FiscalScope {
        domains = Collections.unmodifiableSet(copy(domains, TaxDomain.class));
        incomeCategories = Collections.unmodifiableSet(copy(incomeCategories, IncomeCategory.class));
        operations = Collections.unmodifiableSet(copy(operations, FiscalOperation.class));
        excludedDomains = Collections.unmodifiableSet(copy(excludedDomains, TaxDomain.class));
    }

    public FiscalScope(Set<TaxDomain> domains, Set<IncomeCategory> incomeCategories, Set<FiscalOperation> operations) {
        this(domains, incomeCategories, operations, Set.of());
    }

    private static <E extends Enum<E>> EnumSet<E> copy(Set<E> values, Class<E> type) {
        return values == null || values.isEmpty() ? EnumSet.noneOf(type) : EnumSet.copyOf(values);
    }

    /** Imposto. */
    public enum TaxDomain { IRS, IVA, IRC, IMI, AIMI, IMT }

    /** Categoria de rendimentos do IRS. */
    public enum IncomeCategory { A, B, F, G, H }

    /** Operação/obrigação fiscal sobre a qual a pergunta incide. */
    public enum FiscalOperation {
        RETENCAO, DEDUCAO, CONSERVACAO, TRIBUTACAO_CONJUNTA, CALCULO, DECLARACAO, EMISSAO
    }
}
