package com.knowledgeflow.ai.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.knowledgeflow.ai.conversation.ConversationService.FactState;
import com.knowledgeflow.ai.conversation.ConversationService.Outcome;
import com.knowledgeflow.ai.conversation.ConversationService.Turn;
import com.knowledgeflow.ai.grounding.CompositionProperties;
import com.knowledgeflow.ai.grounding.GroundingProperties;
import com.knowledgeflow.ai.grounding.scope.ApplicabilityMarkerDetector;
import com.knowledgeflow.ai.grounding.scope.CandidateScope;
import com.knowledgeflow.ai.grounding.scope.CandidateScopeLoader;
import com.knowledgeflow.ai.grounding.scope.ConversationFacts;
import com.knowledgeflow.ai.grounding.scope.FiscalScope;
import com.knowledgeflow.ai.grounding.scope.FiscalScope.TaxDomain;
import com.knowledgeflow.ai.grounding.scope.FiscalScopeClassifier;
import com.knowledgeflow.ai.grounding.scope.FiscalScopeFilter;
import com.knowledgeflow.ai.grounding.scope.ScopeCompatibilityGate;
import com.knowledgeflow.ai.grounding.scope.ScopeGateProperties;
import com.knowledgeflow.knowledge.enums.ApplicabilityMarker;
import com.knowledgeflow.rag.RagSearchService;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import com.knowledgeflow.rag.RagSearchService.SourceKind;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * M1 — decisões da conversa com o filtro de âmbito, o classificador e o detector reais; só a recuperação e as regras
 * das unidades são fixadas. Unidades fictícias, regras no vocabulário validado. Nenhuma chamada a modelos.
 */
class ConversationServiceTest {

    static final UUID ORG = UUID.randomUUID();
    static final UUID AIMI_UNIT = UUID.randomUUID();
    static final UUID OTHER_UNIT = UUID.randomUUID();

    final RagSearchService rag = mock(RagSearchService.class);
    final CandidateScopeLoader loader = mock(CandidateScopeLoader.class);
    final Map<UUID, CandidateScope> rules = new HashMap<>();
    final List<String> pipelineQuestions = new ArrayList<>();
    final List<ConversationFacts> pipelineFacts = new ArrayList<>();
    List<RetrievedCase> retrieved = List.of();
    ConversationService service;
    UUID conv;

    final ConversationService.AnswerPipeline pipeline = (question, cases) -> {
        pipelineQuestions.add(question);
        pipelineFacts.add(ConversationFacts.current());
        return new ConversationService.AnswerResult("resposta governada", false, null);
    };

    static RetrievedCase unit(UUID id, String title, double similarity) {
        return new RetrievedCase(title, title, "conteúdo validado fictício", similarity, SourceKind.KNOWLEDGE_QA, id,
                "síntese", 1);
    }

    static FiscalScope domain(TaxDomain d) {
        return new FiscalScope(Set.of(d), Set.of(), Set.of(), Set.of());
    }

    @BeforeEach
    void setUp() {
        when(loader.load(any())).thenAnswer(inv -> {
            Map<UUID, CandidateScope> out = new HashMap<>();
            for (Object id : (java.util.Collection<?>) inv.getArgument(0)) {
                if (rules.containsKey(id)) {
                    out.put((UUID) id, rules.get(id));
                }
            }
            return out;
        });
        when(rag.findSimilar(any(), anyString())).thenAnswer(inv -> retrieved);
        FiscalScopeFilter filter = new FiscalScopeFilter(loader, new FiscalScopeClassifier(),
                new ApplicabilityMarkerDetector(), new ScopeCompatibilityGate(), new ScopeGateProperties(true));
        service = new ConversationService(rag, filter, new FiscalScopeClassifier(), new ApplicabilityMarkerDetector(),
                new GroundingProperties(true, 1, 1, 0.70, true, true), new CompositionProperties("governed", 0.70));
        conv = service.start(ORG).id();
        // Unidade AIMI: exige o contexto AIMI e exclui a renúncia à opção (como a regra validada da AT-FAQ-2721_v2).
        rules.put(AIMI_UNIT, new CandidateScope(domain(TaxDomain.AIMI), Set.of(ApplicabilityMarker.CESSACAO_OPCAO),
                Set.of(ApplicabilityMarker.AIMI)));
        retrieved = List.of(unit(AIMI_UNIT, "Prazo da opção pela tributação conjunta em AIMI", 0.86));
    }

    private Turn say(String message) {
        return service.turn(ORG, conv, message, pipeline).orElseThrow();
    }

    @Test
    void factoEmFaltaDaPerguntaComplementarEmVezDeRespostaLimite() {
        Turn t = say("Qual é o prazo para exercer a opção pela tributação conjunta?");
        assertThat(t.outcome()).isEqualTo(Outcome.FACTS_INSUFFICIENT);
        assertThat(t.complementaryQuestion().marker()).isEqualTo(ApplicabilityMarker.AIMI);
        assertThat(t.reply()).contains("Adicional ao IMI (AIMI)").contains("sim ou não");
        assertThat(pipelineQuestions).isEmpty(); // nada é mobilizado antes de a aplicabilidade estar estabelecida
    }

    @Test
    void esclarecimentoPositivoTornaAplicavelERespondeComOsFactos() {
        say("Qual é o prazo para exercer a opção pela tributação conjunta?");
        Turn t = say("Sim");
        assertThat(t.outcome()).isEqualTo(Outcome.ANSWER);
        assertThat(t.followUp()).isTrue();
        assertThat(t.effectiveQuestion()).isEqualTo("Qual é o prazo para exercer a opção pela tributação conjunta?");
        assertThat(t.factsAfter()).singleElement().satisfies(f -> {
            assertThat(f.marker()).isEqualTo(ApplicabilityMarker.AIMI);
            assertThat(f.state()).isEqualTo(FactState.ESTABLISHED);
        });
        assertThat(pipelineFacts).singleElement()
                .satisfies(f -> assertThat(f.affirmed()).containsExactly(ApplicabilityMarker.AIMI));
    }

    @Test
    void esclarecimentoNegativoTornaInaplicavel() {
        say("Qual é o prazo para exercer a opção pela tributação conjunta?");
        Turn t = say("Não");
        assertThat(t.outcome()).isEqualTo(Outcome.NOT_APPLICABLE);
        assertThat(t.reply()).contains("não se aplica").contains("AIMI");
        assertThat(pipelineQuestions).isEmpty();
    }

    @Test
    void factoDeclaradoNaPerguntaRespondeDirectamente() {
        Turn t = say("Qual é o prazo para exercer a opção pela tributação conjunta em AIMI?");
        assertThat(t.outcome()).isEqualTo(Outcome.ANSWER);
        assertThat(t.factsAfter()).singleElement()
                .satisfies(f -> assertThat(f.state()).isEqualTo(FactState.DECLARED));
    }

    @Test
    void seguimentoComFactoQueExcluiAUnidade() {
        say("Qual é o prazo para exercer a opção pela tributação conjunta em AIMI?");
        Turn t = say("E se eu quiser renunciar à opção?");
        assertThat(t.followUp()).isTrue();
        assertThat(t.effectiveQuestion()).startsWith("Qual é o prazo").endsWith("renunciar à opção?");
        assertThat(t.outcome()).isEqualTo(Outcome.NOT_APPLICABLE);
        assertThat(t.reply()).contains("exclui");
    }

    @Test
    void semUnidadePertinenteEInsuficienciaDeConhecimento() {
        retrieved = List.of(unit(AIMI_UNIT, "Prazo da opção pela tributação conjunta em AIMI", 0.40));
        Turn t = say("Como se calcula a derrama municipal?");
        assertThat(t.outcome()).isEqualTo(Outcome.KNOWLEDGE_INSUFFICIENT);
        assertThat(pipelineQuestions).hasSize(1); // a resposta-limite é a do percurso governado
    }

    @Test
    void factoContraditadoDeixaDeContarEVoltaASerPerguntado() {
        rules.put(OTHER_UNIT, new CandidateScope(domain(TaxDomain.IVA), Set.of(),
                Set.of(ApplicabilityMarker.ACTO_ISOLADO)));
        retrieved = List.of(unit(OTHER_UNIT, "Dedução do IVA num acto isolado", 0.88));
        Turn first = say("Pratiquei um acto isolado: posso deduzir o IVA suportado?");
        assertThat(first.outcome()).isEqualTo(Outcome.ANSWER);
        Turn second = say("Afinal não é um acto isolado.");
        assertThat(second.factsAfter()).singleElement()
                .satisfies(f -> assertThat(f.state()).isEqualTo(FactState.CONTRADICTED));
        assertThat(second.outcome()).isEqualTo(Outcome.FACTS_INSUFFICIENT);
        assertThat(second.complementaryQuestion().marker()).isEqualTo(ApplicabilityMarker.ACTO_ISOLADO);
        Turn third = say("Sim");
        assertThat(third.factsAfter()).singleElement()
                .satisfies(f -> assertThat(f.state()).isEqualTo(FactState.ESTABLISHED));
        assertThat(third.outcome()).isEqualTo(Outcome.ANSWER);
    }

    @Test
    void seguimentoElipticoComOutroImpostoContinuaAConversa() {
        // Ensaio real de 29/12/2026: «E no caso do IRC?» era tratado como pergunta nova.
        retrieved = List.of();
        say("Durante quanto tempo tenho de conservar os documentos de suporte do IVA?");
        Turn t = say("E no caso do IRC?");
        assertThat(t.followUp()).isTrue();
        assertThat(t.effectiveQuestion())
                .isEqualTo("Durante quanto tempo tenho de conservar os documentos de suporte do IVA? E no caso do IRC?");
        // Pergunta longa e autónoma sobre outro imposto: nova pergunta de referência.
        Turn n = say("Qual é o prazo para entregar a declaração periódica do IVA quando há operações com o exterior?");
        assertThat(n.followUp()).isFalse();
    }

    @Test
    void factoContraditadoNaoEReafirmadoPeloTextoDaPerguntaDeReferencia() {
        // Revisão da Entrega 2 (BLOCKER): o texto efectivo voltava a afirmar um marcador contraditado.
        rules.put(OTHER_UNIT, new CandidateScope(domain(TaxDomain.IVA), Set.of(),
                Set.of(ApplicabilityMarker.ACTO_ISOLADO)));
        retrieved = List.of(unit(OTHER_UNIT, "Dedução do IVA num acto isolado", 0.88));
        Turn first = say("Posso deduzir o IVA suportado nesta operação?");
        assertThat(first.outcome()).isEqualTo(Outcome.FACTS_INSUFFICIENT);
        assertThat(say("Não").outcome()).isEqualTo(Outcome.NOT_APPLICABLE);
        Turn t = say("E se for um acto isolado?");
        assertThat(t.effectiveQuestion()).contains("acto isolado");
        assertThat(t.factsAfter()).singleElement()
                .satisfies(f -> assertThat(f.state()).isEqualTo(FactState.CONTRADICTED));
        assertThat(t.outcome()).isEqualTo(Outcome.FACTS_INSUFFICIENT); // pergunta-se, não se mobiliza
        assertThat(pipelineQuestions).isEmpty();
    }

    @Test
    void perguntaNovaNaoHerdaOsFactosDoCasoAnterior() {
        // Revisão da Entrega 2 (MAJOR): factos de um caso anterior transitavam para uma pergunta independente.
        // Desde 30/12/2026 «independente» é mudança de imposto, de operação ou de conhecimento, e não o tamanho.
        say("Qual é o prazo para exercer a opção pela tributação conjunta?");
        assertThat(say("Sim").outcome()).isEqualTo(Outcome.ANSWER); // AIMI estabelecido para este caso
        retrieved = List.of();
        Turn n = say("Quais são as despesas que posso deduzir quando arrendo um imóvel que herdei dos meus pais?");
        assertThat(n.followUp()).isFalse();
        assertThat(n.factsAfter()).isEmpty();
    }

    @Test
    void reformulacaoSobreOMesmoConhecimentoContinuaOCasoComOsFactos() {
        // Experimentação da Administração de 30/12/2026: perguntas longas sobre o mesmo caso abriam tema novo e
        // perdiam o contexto.
        say("Qual é o prazo para exercer a opção pela tributação conjunta?");
        assertThat(say("Sim").outcome()).isEqualTo(Outcome.ANSWER);
        Turn n = say("Quais são os prazos e as condições para exercer a opção pela tributação conjunta dos dois membros do casal?");
        assertThat(n.followUp()).isTrue();
        assertThat(n.factsAfter()).singleElement()
                .satisfies(f -> assertThat(f.state()).isEqualTo(FactState.ESTABLISHED));
        assertThat(n.outcome()).isEqualTo(Outcome.ANSWER);
    }

    @Test
    void mensagemLongaComFactosNovosContinuaOTemaERecuperaAAncora() {
        UUID irc = UUID.randomUUID();
        rules.put(irc, new CandidateScope(domain(TaxDomain.IRC), Set.of(), Set.of()));
        String anchor = "Durante quantos anos deve uma sociedade conservar os documentos contabilísticos para efeitos de IRC?";
        String facts = "A sociedade não exerceu qualquer direito cujo prazo seja superior a dez anos. Isso é suficiente?";
        when(rag.findSimilar(any(), anyString())).thenAnswer(inv -> {
            String q = inv.getArgument(1);
            // Só a pergunta de referência recupera a unidade; a mensagem com factos, sozinha ou junta, não.
            return q.equals(anchor) ? List.of(unit(irc, "Conservação de documentos (IRC)", 0.88)) : List.of();
        });
        Turn first = say(anchor);
        assertThat(first.outcome()).isEqualTo(Outcome.ANSWER);
        Turn t = say(facts);
        assertThat(t.followUp()).isTrue();
        assertThat(t.effectiveQuestion()).isEqualTo(anchor + " " + facts);
        assertThat(t.outcome()).isEqualTo(Outcome.ANSWER); // o conhecimento já encontrado não se perde
        Turn ask = say("Que informações adicionais precisas de conhecer para me poderes dizer se posso destruir esses documentos?");
        assertThat(ask.followUp()).isTrue();
        assertThat(ask.outcome()).isEqualTo(Outcome.ANSWER);
    }

    @Test
    void mensagensDoTemaSeguemParaARespostaOrientada() {
        List<List<ConversationFocus.UserMessage>> topics = new ArrayList<>();
        ConversationService.ConversationalPipeline p = (q, cases, topic, memory) -> {
            topics.add(topic);
            return new ConversationService.AnswerResult("r", false, null);
        };
        service.turn(ORG, conv, "Qual é o prazo para exercer a opção pela tributação conjunta em AIMI?", p);
        service.turn(ORG, conv, "E se só fizermos a opção em Junho?", p);
        assertThat(topics.get(1)).extracting(ConversationFocus.UserMessage::turn).containsExactly(1, 2);
        retrieved = List.of();
        service.turn(ORG, conv, "Quais são as despesas que posso deduzir quando arrendo um imóvel que herdei?", p);
        assertThat(topics.get(2)).extracting(ConversationFocus.UserMessage::turn).containsExactly(3); // tema novo
    }

    @Test
    void nomearUmImpostoNumaConversaSemImpostoProprioNaoMudaDeTema() {
        // Ensaio real de 30/12/2026: «Paguei obras de conservação e o IMI deste ano» abria tema novo.
        UUID prediais = UUID.randomUUID();
        rules.put(prediais, new CandidateScope(new FiscalScope(Set.of(), Set.of(), Set.of(), Set.of()), Set.of(),
                Set.of()));
        retrieved = List.of(unit(prediais, "Despesas dedutíveis aos rendimentos prediais", 0.88));
        say("Que despesas posso deduzir às rendas de um apartamento que tenho arrendado?");
        Turn t = say("Paguei obras de conservação e o IMI deste ano. Posso deduzir as duas?");
        assertThat(t.followUp()).isTrue();
    }

    @Test
    void indicacaoExplicitaDeOutroCasoAbreTemaNovoSemFactos() {
        // Revisão da Entrega 4 (MAJOR): casos independentes sobre a mesma regra partilhavam factos e memória.
        say("Qual é o prazo para exercer a opção pela tributação conjunta?");
        assertThat(say("Sim").outcome()).isEqualTo(Outcome.ANSWER);
        Turn n = say("E noutro caso, de outra pessoa, qual é o prazo para a opção pela tributação conjunta?");
        assertThat(n.followUp()).isFalse();
        assertThat(n.factsAfter()).isEmpty();
    }

    @Test
    void uniaoDasRecuperacoesSemRepetirUnidades() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        List<RetrievedCase> m = ConversationService.merge(List.of(unit(a, "A", 0.80), unit(b, "B", 0.90)),
                List.of(unit(a, "A", 0.86)));
        assertThat(m).extracting(RetrievedCase::sourceQaId).containsExactly(b, a);
        assertThat(m.get(1).similarity()).isEqualTo(0.86);
    }

    @Test
    void unidadeAplicavelSemRespostaVerificadaEDistinguidaDaResposta() {
        ConversationService.AnswerPipeline limited =
                (q, cases) -> new ConversationService.AnswerResult("resposta-limite de selecção", true, null);
        Turn t = service.turn(ORG, conv, "Qual é o prazo para exercer a opção pela tributação conjunta em AIMI?",
                limited).orElseThrow();
        assertThat(t.outcome()).isEqualTo(Outcome.ANSWER_LIMITED);
    }

    @Test
    void conversaExpiradaRecusadaNoAcessoENaVez() {
        service.ageForTest(conv, ConversationService.TTL.plusMinutes(1));
        assertThat(service.turn(ORG, conv, "olá", pipeline)).isEmpty();
        assertThat(service.get(ORG, conv)).isEmpty();
    }

    @Test
    void conversaDeOutraOrganizacaoNaoEAcessivel() {
        assertThat(service.turn(UUID.randomUUID(), conv, "olá", pipeline)).isEmpty();
        assertThat(service.get(UUID.randomUUID(), conv)).isEmpty();
    }
}
