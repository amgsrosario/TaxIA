package com.knowledgeflow.ai.grounding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.knowledgeflow.ai.AIRequest;
import com.knowledgeflow.ai.AIResponse;
import com.knowledgeflow.ai.AIService;
import com.knowledgeflow.ai.grounding.SafeResponseFactory.LimitCause;
import com.knowledgeflow.ai.grounding.scope.FiscalScopeFilter;
import com.knowledgeflow.ai.grounding.scope.FiscalScopeFilter.FilterOutcome;
import com.knowledgeflow.ai.grounding.scope.ScopeReason;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

/**
 * KF-DEMO-PARCEIRO I3: respostas-limite com motivo, sem referências internas, sem declarar inexistente
 * conhecimento não recuperado, e recomendação profissional só quando materialmente justificada.
 */
class LimitAnswerCommunicationTest {

    private static final RetrievedCase CASE = new RetrievedCase("t", "q", "c", 0.9);
    private final SafeResponseFactory factory = new SafeResponseFactory();

    @Test
    void causeDistinguishesRetrievalApplicabilityAndSufficiency() {
        assertThat(GroundingService.limitCause(List.of(), new FilterOutcome(List.of(), Map.of())))
                .isEqualTo(LimitCause.RETRIEVAL_INSUFFICIENT);
        assertThat(GroundingService.limitCause(List.of(CASE), new FilterOutcome(List.of(CASE), Map.of())))
                .isEqualTo(LimitCause.KNOWLEDGE_INSUFFICIENT);
        assertThat(cause(ScopeReason.DOMAIN_EXCLUDED_BY_QUESTION)).isEqualTo(LimitCause.EXCLUDED_BY_QUESTION);
        assertThat(cause(ScopeReason.APPLICABILITY_CONTEXT_MISSING)).isEqualTo(LimitCause.CONTEXT_MISSING);
        // só outro imposto: motivo próprio, sem afirmar inaplicabilidade a uma situação (ensaio real e01/e07)
        assertThat(cause(ScopeReason.DOMAIN_MISMATCH)).isEqualTo(LimitCause.OTHER_TAX_ONLY);
        assertThat(cause(ScopeReason.APPLICABILITY_EXCLUDED)).isEqualTo(LimitCause.NOT_APPLICABLE);
        assertThat(cause(ScopeReason.TECHNICAL_FAILURE)).isEqualTo(LimitCause.APPLICABILITY_UNCONFIRMED);
    }

    @Test
    void mixedReasonsDoNotClaimASingleSpecificCause() {
        var excludedAndMissing = new FilterOutcome(List.of(),
                Map.of(ScopeReason.DOMAIN_EXCLUDED_BY_QUESTION, 1, ScopeReason.APPLICABILITY_CONTEXT_MISSING, 1));
        var excludedAndMismatch = new FilterOutcome(List.of(),
                Map.of(ScopeReason.DOMAIN_EXCLUDED_BY_QUESTION, 1, ScopeReason.DOMAIN_MISMATCH, 1));
        var mismatchAndApplicability = new FilterOutcome(List.of(),
                Map.of(ScopeReason.DOMAIN_MISMATCH, 1, ScopeReason.APPLICABILITY_EXCLUDED, 1));

        assertThat(GroundingService.limitCause(List.of(CASE, CASE), excludedAndMissing)).isEqualTo(LimitCause.MIXED_INAPPLICABILITY);
        assertThat(GroundingService.limitCause(List.of(CASE, CASE), excludedAndMismatch)).isEqualTo(LimitCause.MIXED_INAPPLICABILITY);
        assertThat(GroundingService.limitCause(List.of(CASE, CASE), mismatchAndApplicability)).isEqualTo(LimitCause.NOT_APPLICABLE);
        assertThat(SafeResponseFactory.answerFor(LimitCause.EXCLUDED_BY_QUESTION)).doesNotContain("outro conhecimento");
    }

    @Test
    void technicalFailurePrevailsOverOtherRejections() {
        var outcome = new FilterOutcome(List.of(),
                Map.of(ScopeReason.DOMAIN_MISMATCH, 1, ScopeReason.TECHNICAL_FAILURE, 1));
        assertThat(GroundingService.limitCause(List.of(CASE, CASE), outcome)).isEqualTo(LimitCause.APPLICABILITY_UNCONFIRMED);
    }

    @ParameterizedTest
    @EnumSource(LimitCause.class)
    void limitTextsHaveNoInternalReferencesNorGenericRecommendation(LimitCause cause) {
        String text = SafeResponseFactory.answerFor(cause).toLowerCase();

        assertThat(text).doesNotContain("base de conhecimento", "pareceres", "enriquecid", "contexto",
                "profissional", "sistema", "documentação validada");
    }

    @ParameterizedTest
    @EnumSource(LimitCause.class)
    void eachCauseHasItsOwnText(LimitCause cause) {
        long same = java.util.Arrays.stream(LimitCause.values())
                .filter(c -> SafeResponseFactory.answerFor(c).equals(SafeResponseFactory.answerFor(cause)))
                .count();
        assertThat(same).isEqualTo(1);
    }

    @Test
    void retrievalInsufficiencyDoesNotDeclareTheKnowledgeNonexistent() {
        String text = SafeResponseFactory.answerFor(LimitCause.RETRIEVAL_INSUFFICIENT);

        assertThat(text).contains("não significa que a matéria não esteja tratada");
        assertThat(text.toLowerCase()).doesNotContain("não existe", "inexist");
    }

    @Test
    void refusalWithoutHighRiskHasNoRecommendationNorGenericLimitation() {
        var r = factory.buildRefusal(assessment(false), LimitCause.NOT_APPLICABLE);

        assertThat(r.requiresHumanValidation()).isFalse();
        assertThat(r.validationMessage()).isNull();
        assertThat(r.limitations()).isEmpty();
        assertThat(r.answer()).isEqualTo(SafeResponseFactory.NOT_APPLICABLE_ANSWER);
    }

    @Test
    void highRiskRefusalKeepsASingleProfessionalRecommendation() {
        var r = factory.buildRefusal(assessment(true), LimitCause.KNOWLEDGE_INSUFFICIENT);

        assertThat(r.requiresHumanValidation()).isTrue();
        assertThat(r.validationMessage()).isEqualTo(SafeResponseFactory.HIGH_RISK_MESSAGE);
        assertThat(r.answer()).doesNotContain("profissional");
    }

    @Test
    void rejectedAnswerSaysItOnceWithoutInternalReferences() {
        var r = factory.buildRejected(new AIResponse("p", "m", "x", 1, 1, 1L), assessment(false),
                GroundingValidationResult.noClaimsDetected());

        assertThat(r.answer()).doesNotContain("profissional", "validador");
        assertThat(r.validationMessage()).doesNotContain("validador");
        assertThat(r.requiresHumanValidation()).isTrue();
    }

    @Test
    void modelInstructionsAskForConditionsAndForbidGenericRecommendationsAndInternalReferences() {
        AIService ai = mock(AIService.class);
        when(ai.complete(any())).thenReturn(new AIResponse("p", "m", "Resposta.", 1, 1, 1L));
        GroundingProperties props = new GroundingProperties(true, 1, 1, 0.5, true, true);
        var service = new GroundingService(new ContextSufficiencyEvaluator(props), new AnswerGroundingValidator(props),
                factory, ai, props, FiscalScopeFilter.disabled());

        service.process("Pergunta?", null, List.of(CASE));

        ArgumentCaptor<AIRequest> request = ArgumentCaptor.forClass(AIRequest.class);
        verify(ai).complete(request.capture());
        String prompt = request.getValue().systemPrompt();
        assertThat(prompt).contains("condições, excepções e limitações de aplicação")
                .contains("Se a pergunta descrever uma situação concreta, não concluas sobre ela")
                .contains("Não acrescentes recomendações de consulta a profissionais")
                .contains("não te refiras ao \"contexto\"")
                .doesNotContain("Indica quando a resposta deve ser validada por um profissional qualificado");
    }

    private static LimitCause cause(ScopeReason reason) {
        return GroundingService.limitCause(List.of(CASE), new FilterOutcome(List.of(), Map.of(reason, 1)));
    }

    private static ContextSufficiencyAssessment assessment(boolean highRisk) {
        return new ContextSufficiencyAssessment(AnswerSupportStatus.INSUFFICIENT_CONTEXT, "r", List.of(), 0, 0, 0.0, highRisk);
    }
}
