package com.knowledgeflow.ai.grounding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgeflow.ai.AIRequest;
import com.knowledgeflow.ai.AIResponse;
import com.knowledgeflow.ai.AIService;
import com.knowledgeflow.ai.grounding.GovernedComposer.Classification;
import com.knowledgeflow.ai.grounding.scope.FiscalScopeFilter;
import com.knowledgeflow.ai.transcript.GroundingTrace;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import com.knowledgeflow.rag.RagSearchService.SourceKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** KF-DEMO-PARCEIRO I2: composição governada (a IA classifica; o KnowledgeFlow publica unidades completas). */
class GovernedCompositionTest {

    private static final String Q = "Durante quanto tempo deve uma empresa conservar os livros e registos contabilísticos?";
    private final GovernedComposer composer = new GovernedComposer(new ObjectMapper());
    private final AIService ai = mock(AIService.class);
    private final GroundingProperties props = new GroundingProperties(true, 1, 1, 0.88, true, true);

    private static RetrievedCase unit(String title, String technical, String shortAnswer, double score) {
        return new RetrievedCase(title, title, technical, score, SourceKind.KNOWLEDGE_QA, UUID.randomUUID(), shortAnswer, 10);
    }

    private final RetrievedCase irc = unit("Conservação de livros em IRC",
            "Os livros e registos devem ser conservados durante 10 anos, se outro prazo não resultar de disposição especial.",
            "Durante 10 anos.", 0.86);
    private final RetrievedCase iva = unit("Conservação em IVA",
            "Os sujeitos passivos de IVA conservam os registos durante 10 anos civis.",
            "Os sujeitos passivos de IVA conservam os registos durante 10 anos civis.", 0.84);

    private GroundingService service(double floor) {
        return new GroundingService(new ContextSufficiencyEvaluator(props), new AnswerGroundingValidator(props),
                new SafeResponseFactory(), ai, props, FiscalScopeFilter.disabled(), composer,
                new CompositionProperties("governed", floor));
    }

    private void modelReturns(String json) {
        when(ai.complete(any())).thenReturn(new AIResponse("anthropic", "haiku", json, 900, 60, 10L));
    }

    @AfterEach
    void clear() {
        GroundingTrace.end();
    }

    // --- leitura estrita ---

    @Test
    void parsesValidSelectionAndToleratesOnlyACodeFence() {
        String json = "{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"PERTINENTE\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[],\"situacao_concreta\":false}";
        assertThat(composer.parse(json, 1, Q).protocolError()).isNull();
        assertThat(composer.parse("```json\n" + json + "\n```", 1, Q).protocolError()).isNull();
        assertThat(composer.parse("Aqui está: " + json, 1, Q).protocolError()).isNotNull();
    }

    @Test
    void outOfProtocolSelectionsAreFailures() {
        String ok = "{\"id\":\"U1\",\"classificacao\":\"PERTINENTE\",\"divergencia_campos\":false}";
        assertThat(composer.parse("{\"unidades\":[" + ok + "],\"nao_abrange\":[],\"situacao_concreta\":false,\"x\":1}", 1, Q)
                .protocolError()).isNotNull();
        assertThat(composer.parse("{\"unidades\":[],\"nao_abrange\":[],\"situacao_concreta\":false}", 1, Q)
                .protocolError()).isNotNull();
        assertThat(composer.parse("{\"unidades\":[" + ok + ",{\"id\":\"U9\",\"classificacao\":\"PERTINENTE\","
                + "\"divergencia_campos\":false}],\"nao_abrange\":[],\"situacao_concreta\":false}", 1, Q).protocolError())
                .isNotNull();
        assertThat(composer.parse("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"TALVEZ\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[],\"situacao_concreta\":false}", 1, Q).protocolError()).isNotNull();
        assertThat(composer.parse("{\"unidades\":[" + ok + "," + ok + "],\"nao_abrange\":[],\"situacao_concreta\":false}", 1, Q)
                .protocolError()).isNotNull();
        assertThat(composer.parse("", 1, Q).protocolError()).isNotNull();
    }

    @Test
    void notCoveredItemsMustBeLiteralExcerptsOfTheQuestion() {
        assertThat(GovernedComposer.questionExcerpt("conservar os livros", Q)).isEqualTo("conservar os livros");
        // grafia do modelo diferente: publica-se o texto tal como está na pergunta
        assertThat(GovernedComposer.questionExcerpt("REGISTOS contabilisticos", Q)).isEqualTo("registos contabilísticos");
        assertThat(GovernedComposer.questionExcerpt("prazo de 10 anos", Q)).isNull();
        assertThat(GovernedComposer.questionExcerpt("artigo aplicável à empresa", Q)).isNull();
        assertThat(GovernedComposer.questionExcerpt("a empresa está isenta desta obrigação", Q)).isNull();
        // reordenação e palavras curtas acrescentadas já não passam
        assertThat(GovernedComposer.questionExcerpt("registos e livros", Q)).isNull();
        assertThat(GovernedComposer.questionExcerpt("os livros conservar", Q)).isNull();
        String q2 = "A empresa pode deduzir despesas?";
        assertThat(GovernedComposer.questionExcerpt("empresa não pode deduzir despesas", q2)).isNull();
        assertThat(GovernedComposer.questionExcerpt("empresa pode deduzir despesas", q2)).isEqualTo("empresa pode deduzir despesas");
        assertThat(GovernedComposer.questionExcerpt("livros", Q)).isEqualTo("livros"); // uma só palavra literal
    }

    // --- composição ---

    @Test
    void publishesWholeUnitsAndOnlyValidatedTextOrFixedLines() {
        String body = GovernedComposer.compose(List.of(irc, iva), Map.of(), List.of("conservar os livros"), true);

        List<String> allowed = new ArrayList<>(List.of(
                "**" + irc.title() + "**", "**" + iva.title() + "**", irc.content(), irc.shortAnswer(), iva.content(),
                GovernedComposer.SUMMARY_LABEL, GovernedComposer.DEVELOPMENT_LABEL, GovernedComposer.SEPARATOR,
                GovernedComposer.provenance(irc), GovernedComposer.provenance(iva),
                GovernedComposer.NOT_COVERED_HEADING + "\n- «conservar os livros»",
                GovernedComposer.CONCRETE_SITUATION_NOTICE, GovernedComposer.SELECTION_NOTICE));
        for (String paragraph : body.split("\n\n")) {
            assertThat(allowed).as("parágrafo publicado: %s", paragraph).contains(paragraph);
        }
        assertThat(body).contains(irc.content(), irc.shortAnswer(), iva.content());
        // síntese igual ao desenvolvimento: os dois campos continuam publicados e identificados
        assertThat(body.split(java.util.regex.Pattern.quote(iva.content()), -1)).hasSize(3);
        assertThat(body.split(java.util.regex.Pattern.quote(GovernedComposer.SUMMARY_LABEL), -1)).hasSize(3);
        assertThat(body).contains("versão 10");
    }

    @Test
    void divergenceIsShownNotResolvedAndNoticesOnlyWhenIndicated() {
        String flagged = GovernedComposer.compose(List.of(irc), Map.of(irc, true), List.of(), false);
        String plain = GovernedComposer.compose(List.of(irc), Map.of(irc, false), List.of(), false);

        assertThat(flagged).contains(GovernedComposer.DIVERGENCE_NOTICE, irc.content(), irc.shortAnswer());
        assertThat(plain).doesNotContain(GovernedComposer.DIVERGENCE_NOTICE, GovernedComposer.CONCRETE_SITUATION_NOTICE,
                GovernedComposer.NOT_COVERED_HEADING);
        assertThat(plain).contains(GovernedComposer.SELECTION_NOTICE);
    }

    // --- percurso completo ---

    @Test
    void onlyPertinentUnitsArePublishedAndAreTheOnlySources() {
        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"PERTINENTE\",\"divergencia_campos\":false},"
                + "{\"id\":\"U2\",\"classificacao\":\"NAO_PERTINENTE\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[],\"situacao_concreta\":false}");

        GroundedAIResponse r = service(0.80).process(Q, null, List.of(irc, iva));

        assertThat(r.answer()).contains(irc.content(), irc.shortAnswer()).doesNotContain(iva.content());
        assertThat(r.sources()).extracting(AnswerSource::sourceQaId).containsExactly(irc.sourceQaId());
        assertThat(r.foundations()).extracting(GroundingFoundation::sourceQaId).containsExactly(irc.sourceQaId());
        // sem parte não abrangida identificada: SUPPORTED, mas marcada como composição literal
        // (a projecção não declara suficiência; ver DocumentedTaxiaAnswerMapperTest)
        assertThat(r.supportStatus()).isEqualTo(AnswerSupportStatus.SUPPORTED);
        assertThat(r.literalComposition()).isTrue();
        assertThat(r.providerCalled()).isTrue();
        assertThat(r.inputTokens()).isEqualTo(900);
    }

    @Test
    void unitsBetweenTheFloorAndTheLegacyThresholdReachTheModel() {
        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"PERTINENTE\",\"divergencia_campos\":false},"
                + "{\"id\":\"U2\",\"classificacao\":\"PERTINENTE\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[],\"situacao_concreta\":false}");

        service(0.80).process(Q, null, List.of(irc, iva)); // 0.86 e 0.84, abaixo de 0.88

        ArgumentCaptor<AIRequest> req = ArgumentCaptor.forClass(AIRequest.class);
        verify(ai).complete(req.capture());
        assertThat(req.getValue().systemPrompt()).isEqualTo(GovernedComposer.SYSTEM_PROMPT);
        assertThat(req.getValue().userMessage()).contains("UNIDADE U1", "UNIDADE U2", irc.shortAnswer(), irc.content());
    }

    @Test
    void belowTheFloorThereIsNoCallAndTheCauseIsRetrieval() {
        GroundedAIResponse r = service(0.90).process(Q, null, List.of(irc, iva));

        verify(ai, never()).complete(any());
        assertThat(r.answer()).isEqualTo(SafeResponseFactory.RETRIEVAL_INSUFFICIENT_ANSWER);
    }

    @Test
    void noPertinentUnitGivesALimitAnswerWithoutModelText() {
        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"NAO_PERTINENTE\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[\"conservar os livros\"],\"situacao_concreta\":false}");
        assertThat(service(0.80).process(Q, null, List.of(irc)).answer()).isEqualTo(SafeResponseFactory.NOT_RESPONSIVE_ANSWER);

        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"INAPLICAVEL\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[],\"situacao_concreta\":true}");
        GroundedAIResponse r = service(0.80).process(Q, null, List.of(irc));
        assertThat(r.answer()).isEqualTo(SafeResponseFactory.NOT_APPLICABLE_ANSWER);
        assertThat(r.sources()).isEmpty();
        assertThat(r.foundations()).isEmpty();
    }

    @Test
    void protocolFailureOrCallFailureNeverPublishesFreeText() {
        modelReturns("Os livros devem ser conservados durante 12 anos.");
        GroundedAIResponse r = service(0.80).process(Q, null, List.of(irc));
        assertThat(r.answer()).isEqualTo(SafeResponseFactory.SELECTION_FAILED_ANSWER).doesNotContain("12 anos");
        assertThat(r.providerCalled()).isTrue();

        when(ai.complete(any())).thenThrow(new IllegalStateException("x"));
        assertThat(service(0.80).process(Q, null, List.of(irc)).answer()).isEqualTo(SafeResponseFactory.SELECTION_FAILED_ANSWER);
    }

    @Test
    void notCoveredThatIntroducesContentIsDroppedAndPartialIsSignalled() {
        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"PERTINENTE\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[\"registos contabilísticos\",\"o prazo especial de 12 anos\"],\"situacao_concreta\":false}");

        GroundedAIResponse r = service(0.80).process(Q, null, List.of(irc));

        assertThat(r.answer()).contains("- «registos contabilísticos»").doesNotContain("12 anos");
        assertThat(r.supportStatus()).isEqualTo(AnswerSupportStatus.PARTIALLY_SUPPORTED);
        assertThat(r.missingInformation()).hasSize(2).first().isEqualTo("registos contabilísticos");
        assertThat(r.answer()).contains(GovernedComposer.UNDISPLAYED_FURTHER_GAP_NOTICE);
    }

    @Test
    void wholeNotCoveredListRejectedStillNeverDeclaresSufficientSupport() {
        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"PERTINENTE\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[\"o prazo especial de 12 anos\",\"empresa não deve conservar\"],\"situacao_concreta\":false}");

        GroundedAIResponse r = service(0.80).process(Q, null, List.of(irc));

        assertThat(r.answer()).doesNotContain("12 anos", "não deve conservar", GovernedComposer.NOT_COVERED_HEADING);
        // a lacuna identificada não se perde: linha fixa e suporte parcial
        assertThat(r.answer()).contains(GovernedComposer.UNDISPLAYED_GAP_NOTICE)
                .doesNotContain(GovernedComposer.UNDISPLAYED_FURTHER_GAP_NOTICE);
        assertThat(r.missingInformation()).hasSize(1);
        assertThat(r.supportStatus()).isEqualTo(AnswerSupportStatus.PARTIALLY_SUPPORTED);
        assertThat(r.literalComposition()).isTrue();
    }

    @Test
    void repeatedLiteralExcerptIsShownOnceWithoutFixedNotice() {
        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"PERTINENTE\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[\"conservar os livros\",\"Conservar os livros\"],\"situacao_concreta\":false}");

        GroundedAIResponse r = service(0.80).process(Q, null, List.of(irc));

        assertThat(r.answer()).doesNotContain(GovernedComposer.UNDISPLAYED_GAP_NOTICE,
                GovernedComposer.UNDISPLAYED_FURTHER_GAP_NOTICE);
        assertThat(r.answer().split("«conservar os livros»", -1)).hasSize(2);
        assertThat(r.missingInformation()).containsExactly("conservar os livros");
    }

    @Test
    void mixedClassificationsDoNotDeclareTheKnowledgeInapplicable() {
        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"INAPLICAVEL\",\"divergencia_campos\":false},"
                + "{\"id\":\"U2\",\"classificacao\":\"NAO_PERTINENTE\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[],\"situacao_concreta\":false}");
        GroundedAIResponse r = service(0.80).process(Q, null, List.of(irc, iva));
        assertThat(r.answer()).isEqualTo(SafeResponseFactory.MIXED_SELECTION_ANSWER);

        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"INAPLICAVEL\",\"divergencia_campos\":false},"
                + "{\"id\":\"U2\",\"classificacao\":\"INAPLICAVEL\",\"divergencia_campos\":false}],"
                + "\"nao_abrange\":[],\"situacao_concreta\":false}");
        assertThat(service(0.80).process(Q, null, List.of(irc, iva)).answer())
                .isEqualTo(SafeResponseFactory.NOT_APPLICABLE_ANSWER);
    }

    @Test
    void fieldsDifferingOnlyInWhitespaceAreBothReproducedLiterally() {
        RetrievedCase spaced = new RetrievedCase("Unidade", "q", "Texto  validado.\nSegunda linha.", 0.9,
                SourceKind.KNOWLEDGE_QA, UUID.randomUUID(), "Texto validado. Segunda linha.", 3);
        String body = GovernedComposer.compose(List.of(spaced), Map.of(), List.of(), false);
        assertThat(body).contains("Texto  validado.\nSegunda linha.", "Texto validado. Segunda linha.",
                GovernedComposer.SUMMARY_LABEL, GovernedComposer.DEVELOPMENT_LABEL);
    }

    @Test
    void emptyDevelopmentIsIndicatedAndTheSummaryIsNotRepeatedAsDevelopment() {
        RetrievedCase noDev = new RetrievedCase("Unidade", "q", "", 0.9,
                SourceKind.KNOWLEDGE_QA, UUID.randomUUID(), "Síntese.", 3);
        String body = GovernedComposer.compose(List.of(noDev), Map.of(), List.of(), false);
        assertThat(body).contains(GovernedComposer.NO_DEVELOPMENT);
        assertThat(body.split("Síntese\\.", -1)).hasSize(2);
    }

    @Test
    void missingSummaryIsIndicatedByAFixedLine() {
        RetrievedCase noSummary = new RetrievedCase("Unidade", "q", "Desenvolvimento.", 0.9,
                SourceKind.KNOWLEDGE_QA, UUID.randomUUID(), null, 3);
        String body = GovernedComposer.compose(List.of(noSummary), Map.of(noSummary, true), List.of(), false);
        assertThat(body).contains(GovernedComposer.SUMMARY_LABEL, GovernedComposer.NO_SUMMARY,
                GovernedComposer.DEVELOPMENT_LABEL, "Desenvolvimento.").doesNotContain(GovernedComposer.DIVERGENCE_NOTICE);
    }

    @Test
    void documentsWithoutValidatedUnitAreNeverPublished() {
        RetrievedCase doc = new RetrievedCase("Documento", "q", "texto de documento", 0.95);
        GroundedAIResponse r = service(0.80).process(Q, null, List.of(doc));

        verify(ai, never()).complete(any());
        assertThat(r.answer()).doesNotContain("texto de documento");
    }

    @Test
    void selectionIsTracedForTheTranscript() {
        modelReturns("{\"unidades\":[{\"id\":\"U1\",\"classificacao\":\"PERTINENTE\",\"divergencia_campos\":true}],"
                + "\"nao_abrange\":[],\"situacao_concreta\":false}");
        GroundingTrace.begin();

        service(0.80).process(Q, null, List.of(irc));

        GroundingTrace trace = GroundingTrace.end();
        assertThat(trace.facts()).containsKeys("selection", "sentToModel", "compositionMode");
        assertThat(trace.decisions()).anyMatch(d -> d.stage().equals("selection")
                && d.outcome().equals(Classification.PERTINENTE.name() + ":FIELDS_DIVERGE"));
    }

    @Test
    void legacyRemainsTheDefault() {
        when(ai.complete(any())).thenReturn(new AIResponse("p", "m", "Resposta redigida.", 1, 1, 1L));
        var legacy = new GroundingService(new ContextSufficiencyEvaluator(props), new AnswerGroundingValidator(props),
                new SafeResponseFactory(), ai, props, FiscalScopeFilter.disabled());

        assertThat(legacy.process(Q, null, List.of(unit("t", "c", "s", 0.95))).answer()).isEqualTo("Resposta redigida.");
        assertThat(Arrays.asList(new CompositionProperties(null, null).governed(),
                new CompositionProperties("legacy", 0.8).governed(), new CompositionProperties("governed", 0.8).governed()))
                .containsExactly(false, false, true);
    }
}
