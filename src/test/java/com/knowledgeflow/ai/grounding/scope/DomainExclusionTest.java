package com.knowledgeflow.ai.grounding.scope;

import static org.assertj.core.api.Assertions.assertThat;

import com.knowledgeflow.ai.grounding.scope.FiscalScope.FiscalOperation;
import com.knowledgeflow.ai.grounding.scope.FiscalScope.TaxDomain;
import com.knowledgeflow.knowledge.enums.KnowledgeTopic;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

/**
 * KF-DEMO-PARCEIRO I1: exclusão expressa de um imposto na pergunta. A exclusão retira o imposto da
 * pergunta e rejeita as candidatas que o tenham entre os seus; a dúvida, a comparação e a referência
 * contextual não são exclusão, e as perguntas sobre vários impostos mantêm-se.
 */
class DomainExclusionTest {

    private final FiscalScopeClassifier classifier = new FiscalScopeClassifier();
    private final ScopeCompatibilityGate gate = new ScopeCompatibilityGate();

    @ParameterizedTest(name = "[{index}] {0}")
    @CsvSource(delimiter = '|', value = {
            "Quanto tempo tenho de conservar as faturas em IRS? Não é IRC.|IRC",
            "Sou trabalhador por conta de outrem, não estou sujeito a IRC. Durante quanto tempo devo guardar os recibos?|IRC",
            "Conservação de documentos para efeitos de IRS, sem ser IRC|IRC",
            "Prazo de conservação de documentos, excluindo o IRC|IRC",
            "Pergunto sobre IRS, não IRC: quanto tempo conservo as faturas?|IRC",
            "Quanto tempo devo conservar as faturas, não sendo sujeito a IRC?|IRC",
            "Durante quanto tempo guardo os documentos? Não se trata de IRC.|IRC",
            "Fora do IRC, qual o prazo de conservação das faturas?|IRC",
            "Para efeitos de IRC e não de IRS, durante quanto tempo conservo os documentos?|IRS",
            "Tributação conjunta no AIMI, não no IMI|IMI",
            "Quem não é sujeito a IRC tem de conservar os documentos durante quanto tempo?|IRC",
    })
    void expressExclusionRemovesTheDomain(String question, TaxDomain excluded) {
        FiscalScope scope = classifier.classify(question);

        assertThat(scope.excludedDomains()).containsExactly(excluded);
        assertThat(scope.domains()).doesNotContain(excluded);
    }

    @Test
    void exclusionChainedByNemExcludesEveryDomain() {
        FiscalScope scope = classifier.classify("Não é IRS nem IRC: é sobre o IVA das faturas.");

        assertThat(scope.excludedDomains()).containsExactlyInAnyOrder(TaxDomain.IRS, TaxDomain.IRC);
        assertThat(scope.domains()).containsExactly(TaxDomain.IVA);
    }

    @Test
    void trabalhoDependenteWithIrcExcludedIsIrsOnly() {
        FiscalScope scope = classifier.classify(
                "Sou trabalhador por conta de outrem, não estou sujeito a IRC. Durante quanto tempo devo guardar os recibos?");

        assertThat(scope.domains()).containsExactly(TaxDomain.IRS);
    }

    @Test
    void excludingIrsDoesNotReintroduceItThroughIncomeCategories() {
        FiscalScope scope = classifier.classify("Rendas recebidas por uma sociedade, não é IRS: como declaro?");

        assertThat(scope.excludedDomains()).containsExactly(TaxDomain.IRS);
        assertThat(scope.domains()).doesNotContain(TaxDomain.IRS);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @CsvSource(delimiter = '|', value = {
            "Não sei se é IRS ou IRC: como conservo as faturas?",
            "Não é IRC?",
            "Qual a diferença entre IRS e IRC na conservação de documentos?",
            "Como no IRC, o prazo no IRS também é de 10 anos?",
            "Não pago IVA; tenho de emitir fatura?",
            "Se não for IRC, qual é o prazo de conservação?",
            "Tenho rendimentos sujeitos a IRS e a IVA: quanto tempo guardo as faturas?",
            "Sou não residente: que IRS pago sobre as rendas?",
            "Será que não é IRC?",
            "Porque não é IRC?",
            "Porque não é IRC neste caso?",
            "Então não é IRC?",
            "Neste caso não é o IRC?",
            "E não é IRC neste caso?",
            "Então não IRC?",
            "Não é IRC, neste caso?",
            "Não sei se é IRS ou não é IRC",
            "É IRS ou não é IRC?",
            "Talvez não seja IRC, mas sim IRS?",
            "Talvez, não seja IRC, mas sim IRS?",
            "Não sei se, afinal, não é IRC ou IRS.",
            "Não sei se não é IRC em vez de IRS.",
            "Então, não é IRC, pois não?",
            "Mas não é IRC?",
            "Não é IRC? Pergunto sobre IRS.",
    })
    void doubtComparisonAndContextAreNotExclusion(String question) {
        assertThat(classifier.classify(question).excludedDomains()).isEmpty();
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @CsvSource(delimiter = '|', value = {
            "O que se aplica a IRS e não IRC?",
            "O que se aplica a IRS e não ao IRC?",
            "Aplica-se ao IRS mas não ao IRC?",
            "Vale para IRS mas não é IRC?",
            "Que prazo vale em IRS, não IRC?",
            "Não IRC, apenas IRS, qual o prazo?",
            "Não é IRC, é IRS, certo?",
            "Porque não é IRC e sim IRS?",
            "Qual o prazo em IRS e não IRC?",
            "Quais os prazos do IRS e não do IRC?",
            "Ou seja, IRS e não IRC?",
    })
    void contrastiveExclusionInsideAQuestionIsStillExclusion(String question) {
        FiscalScope query = classifier.classify(question);

        assertThat(query.excludedDomains()).containsExactly(TaxDomain.IRC);
        assertThat(gate.decide(query, scope(TaxDomain.IRS, TaxDomain.IRC)).reason())
                .isEqualTo(ScopeReason.DOMAIN_EXCLUDED_BY_QUESTION);
    }

    @Test
    void multiDomainQuestionsKeepAllDomains() {
        FiscalScope scope = classifier.classify("Tenho rendimentos sujeitos a IRS e a IVA: quanto tempo guardo as faturas?");

        assertThat(scope.domains()).contains(TaxDomain.IRS, TaxDomain.IVA);
        assertThat(scope.operations()).contains(FiscalOperation.CONSERVACAO);
    }

    @Test
    void gateRejectsCandidateOfAnExcludedDomainEvenWithOtherDomains() {
        FiscalScope query = classifier.classify("Pergunto sobre IRS, não IRC: quanto tempo conservo as faturas?");

        assertThat(gate.decide(query, scope(TaxDomain.IRC)).reason()).isEqualTo(ScopeReason.DOMAIN_EXCLUDED_BY_QUESTION);
        assertThat(gate.decide(query, scope(TaxDomain.IRS, TaxDomain.IRC)).reason())
                .isEqualTo(ScopeReason.DOMAIN_EXCLUDED_BY_QUESTION);
        assertThat(gate.decide(query, scope(TaxDomain.IRS)).allowed()).isTrue();
        assertThat(gate.decide(query, new FiscalScope(Set.of(), Set.of(), Set.of())).allowed()).isTrue();
    }

    @Test
    void withoutExclusionTheGateKeepsTheSharedDomainRule() {
        FiscalScope query = classifier.classify("Qual a diferença entre IRS e IRC na conservação de documentos?");

        assertThat(gate.decide(query, scope(TaxDomain.IRC)).allowed()).isTrue();
        assertThat(gate.decide(query, scope(TaxDomain.IVA)).reason()).isEqualTo(ScopeReason.DOMAIN_MISMATCH);
    }

    @Test
    void candidateScopeIgnoresExclusionForms() {
        FiscalScope candidate = classifier.classifyCandidate(KnowledgeTopic.IRS, null,
                "Quem não é sujeito a IRC tem de conservar os documentos?");

        assertThat(candidate.domains()).contains(TaxDomain.IRC, TaxDomain.IRS);
        assertThat(candidate.excludedDomains()).isEmpty();
    }

    @Test
    void candidateScopeIsExactlyAsBeforeI1EvenWithNegatedDomainAndIncomeCategory() {
        // Antes do I1: "irc" na candidata é domínio e contexto de IRC, por isso a categoria F não
        // acrescenta IRS. A exclusão não pode mudar esta inferência nas Q&A instaladas.
        FiscalScope candidate = classifier.classifyCandidate(null, null,
                "Como são tributadas as rendas recebidas por quem não é sujeito a IRC?");

        assertThat(candidate.domains()).containsExactly(TaxDomain.IRC);
        assertThat(candidate.excludedDomains()).isEmpty();
    }

    private static FiscalScope scope(TaxDomain... domains) {
        return new FiscalScope(Set.of(domains), Set.of(), Set.of());
    }
}
