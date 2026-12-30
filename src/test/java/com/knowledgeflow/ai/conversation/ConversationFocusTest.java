package com.knowledgeflow.ai.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgeflow.ai.AIRequest;
import com.knowledgeflow.ai.AIResponse;
import com.knowledgeflow.ai.conversation.ConversationFocus.ConditionState;
import com.knowledgeflow.ai.conversation.ConversationFocus.Focused;
import com.knowledgeflow.ai.conversation.ConversationFocus.Sentence;
import com.knowledgeflow.ai.conversation.ConversationFocus.UserMessage;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import com.knowledgeflow.rag.RagSearchService.SourceKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * M1 — resposta orientada à pergunta. Texto validado fictício (estrutura de uma unidade real: artigos, números,
 * condições); o modelo é substituído por respostas fixas. Nenhuma chamada a modelos.
 */
class ConversationFocusTest {

    static final String SUMMARY = "Os registos devem ser conservados durante 10 anos (art. 5.º, n.º 1, do Código X).";
    static final String DEVELOPMENT = "Nos termos do art. 5.º, n.º 1, do Código X, os registos são conservados por 10"
            + " anos, se outro prazo não resultar de disposição especial. Sempre que o titular exerça um direito de"
            + " prazo superior, a obrigação mantém-se até ao termo desse prazo.\n\nA conservação faz-se em boa ordem.";

    static final RetrievedCase UNIT = new RetrievedCase("Prazo de conservação dos registos",
            "Prazo de conservação dos registos", DEVELOPMENT, 0.9, SourceKind.KNOWLEDGE_QA, UUID.randomUUID(),
            SUMMARY, 7);

    final List<AIRequest> requests = new ArrayList<>();
    String modelReply;

    ConversationFocus focus() {
        return new ConversationFocus(req -> {
            requests.add(req);
            if (modelReply == null) throw new IllegalStateException("indisponível");
            return new AIResponse("teste", "teste", modelReply, 10, 10, 1);
        }, new ObjectMapper());
    }

    static List<UserMessage> conversation() {
        return List.of(new UserMessage(1, "Durante quantos anos devo conservar os registos?"),
                new UserMessage(2, "Não exerci nenhum direito de prazo superior. Posso destruí-los?"));
    }

    @Test
    void frasesSaoExcertosExactosESemCortesEmAbreviaturas() {
        List<Sentence> s = ConversationFocus.split("U1.D", DEVELOPMENT);
        assertThat(s).extracting(Sentence::text).containsExactly(
                "Nos termos do art. 5.º, n.º 1, do Código X, os registos são conservados por 10 anos, se outro prazo"
                        + " não resultar de disposição especial.",
                "Sempre que o titular exerça um direito de prazo superior, a obrigação mantém-se até ao termo desse"
                        + " prazo.",
                "A conservação faz-se em boa ordem.");
        s.forEach(x -> assertThat(DEVELOPMENT).contains(x.text()));
        assertThat(ConversationFocus.split("U1.S", SUMMARY)).singleElement()
                .satisfies(x -> assertThat(x.text()).isEqualTo(SUMMARY));
    }

    @Test
    void condicoesIdentificadasDeterministicamente() {
        assertThat(ConversationFocus.isCondition("Se exercer um direito de prazo superior, mantém-se.")).isTrue();
        assertThat(ConversationFocus.isCondition("São 10 anos, se outro prazo não resultar de lei.")).isTrue();
        assertThat(ConversationFocus.isCondition("A opção mantém-se, sem prejuízo de regularização.")).isTrue();
        assertThat(ConversationFocus.isCondition("Desde que o pedido seja feito, aplica-se.")).isTrue();
        assertThat(ConversationFocus.isCondition("A opção mantém-se até eventual renúncia.")).isFalse();
        assertThat(ConversationFocus.isCondition("No caso concreto, a verificação não foi feita.")).isFalse();
        assertThat(ConversationFocus.isCondition("Não se aplica a esta operação.")).isTrue(); // restrição
        assertThat(ConversationFocus.isCondition("A opção produz efeitos no ano seguinte.")).isFalse();
    }

    static final String C1 = "Nos termos do art. 5.º, n.º 1, do Código X, os registos são conservados por 10 anos, se"
            + " outro prazo não resultar de disposição especial.";
    static final String C2 = "Sempre que o titular exerça um direito de prazo superior, a obrigação mantém-se até ao"
            + " termo desse prazo.";

    static int occurrences(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) n++;
        return n;
    }

    @Test
    void respostaOrientadaComFrasesLiteraisCondicoesEOQueFaltaConfirmar() {
        modelReply = """
                {"frases":["U1.S1"],"condicoes":[
                  {"id":"C1","estado":"POR_ESCLARECER","excerto":""},
                  {"id":"C2","estado":"RESPONDIDA","excerto":"Não exerci nenhum direito de prazo superior"}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), conversation()).orElseThrow();
        // A frase da síntese repete a condição C1: mostra-se o texto completo da condição, com a ressalva e o estado.
        assertThat(f.reply())
                .contains(ConversationFocus.ANSWER_HEADING)
                .contains("> " + C1 + "\n> " + ConversationFocus.TO_CONFIRM)
                .doesNotContain(SUMMARY)
                .contains(ConversationFocus.CONDITIONS_HEADING + "\n- «" + C2 + "»\n  _— sobre isto, indicou: «Não"
                        + " exerci nenhum direito de prazo superior» (vez 2)_")
                .contains("versão 7").contains(ConversationFocus.MATCHING_NOTICE)
                .contains(ConversationFocus.REMAINDER_HEADING + "\n- A conservação faz-se em boa ordem."); // nunca omitida
        assertThat(occurrences(f.reply(), C1)).isEqualTo(1);
        assertThat(occurrences(f.reply(), C2)).isEqualTo(1);
        assertThat(f.conditions()).extracting(c -> c.state())
                .containsExactly(ConditionState.POR_ESCLARECER, ConditionState.RESPONDIDA);
        // O modelo recebe a conversa e as condições, não redige.
        assertThat(requests.get(0).userMessage()).contains("V2 (PERGUNTA ACTUAL)").contains("C2 (U1.D2)");
    }

    @Test
    void respostaAtribuidaACondicaoErradaNaoEAceite() {
        // Ensaio real de 30/12/2026: o modelo trocou as respostas entre as duas condições.
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"RESPONDIDA","excerto":"Não exerci nenhum direito de prazo superior"},
                  {"id":"C2","estado":"POR_ESCLARECER","excerto":""}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), conversation()).orElseThrow();
        assertThat(f.conditions()).allSatisfy(c -> assertThat(c.state()).isEqualTo(ConditionState.POR_ESCLARECER));
        assertThat(f.reply()).doesNotContain("sobre isto, indicou");
    }

    @Test
    void oQueOUtilizadorJaDisseNoTemaNaoSePerdeNaVezSeguinte() {
        java.util.Map<String, ConversationFocus.Remembered> memory = new java.util.HashMap<>();
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"POR_ESCLARECER","excerto":""},
                  {"id":"C2","estado":"RESPONDIDA","excerto":"Não exerci nenhum direito de prazo superior"}],
                 "nao_abrange":[]}""";
        focus().focus(List.of(UNIT), conversation(), memory).orElseThrow();
        List<UserMessage> later = new ArrayList<>(conversation());
        later.add(new UserMessage(3, "E se forem registos de há doze anos?"));
        modelReply = """
                {"frases":["U1.D1"],"condicoes":[
                  {"id":"C1","estado":"POR_ESCLARECER","excerto":""},
                  {"id":"C2","estado":"POR_ESCLARECER","excerto":""}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), later, memory).orElseThrow();
        assertThat(f.conditions().get(1).state()).isEqualTo(ConditionState.RESPONDIDA);
        assertThat(f.conditions().get(1).turn()).isEqualTo(2);
        assertThat(f.reply()).contains("(vez 2)");
    }

    @Test
    void frasesRepetidasMostramSeUmaSoVez() {
        modelReply = """
                {"frases":["U1.S1","U1.D1"],"condicoes":[
                  {"id":"C1","estado":"ALHEIA","excerto":""},{"id":"C2","estado":"ALHEIA","excerto":""}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), conversation()).orElseThrow();
        assertThat(occurrences(f.reply(), C1)).isEqualTo(1);
        assertThat(f.reply()).doesNotContain(SUMMARY).contains(ConversationFocus.OTHER_CONDITIONS_HEADING + "\n- «" + C2);
    }

    @Test
    void excertoQueSoRepeteOAssuntoDaUnidadeNaoRespondeACondicao() {
        // Ensaio real de 30/12/2026 (2.º): «documentos de 2015» foi tomado como resposta à ressalva da disposição
        // especial por partilhar «documentos». Aqui: «registos de 2015» com a unidade sobre registos.
        List<UserMessage> m = List.of(new UserMessage(1, "Durante quantos anos devo conservar os registos?"),
                new UserMessage(2, "Então posso destruir os registos de 2015?"));
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"RESPONDIDA","excerto":"registos de 2015"},
                  {"id":"C2","estado":"POR_ESCLARECER","excerto":""}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), m).orElseThrow();
        assertThat(f.conditions().get(0).state()).isEqualTo(ConditionState.POR_ESCLARECER);
        assertThat(f.reply()).doesNotContain(ConversationFocus.ALL_ANSWERED_NOTICE);
    }

    @Test
    void condicaoJulgadaAlheiaNaoContaComoRespondida() {
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"ALHEIA","excerto":""},
                  {"id":"C2","estado":"RESPONDIDA","excerto":"Não exerci nenhum direito de prazo superior"}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), conversation()).orElseThrow();
        assertThat(f.reply()).doesNotContain(ConversationFocus.ALL_ANSWERED_NOTICE);
        assertThat(ConversationFocus.SYSTEM_PROMPT).contains("que informação falta");
    }

    @Test
    void perguntaDoUtilizadorNaoEDeclaracaoDeFacto() {
        // Revisão da Entrega 4 (MAJOR): uma pergunta sobre a condição não declara um facto sobre ela.
        List<UserMessage> m = List.of(new UserMessage(1, "Durante quantos anos devo conservar os registos?"),
                new UserMessage(2, "E se o titular exercer um direito de prazo superior?"));
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"POR_ESCLARECER","excerto":""},
                  {"id":"C2","estado":"RESPONDIDA","excerto":"o titular exercer um direito de prazo superior"}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), m).orElseThrow();
        assertThat(f.conditions().get(1).state()).isEqualTo(ConditionState.POR_ESCLARECER);
    }

    @Test
    void umSoTermoComumNaoBastaParaAtribuir() {
        assertThat(ConversationFocus.bestMatch("um direito qualquer", cond(1), conds())).isFalse();
        assertThat(ConversationFocus.bestMatch("não exerci nenhum direito superior", cond(1), conds())).isTrue();
    }

    static List<ConversationFocus.Condition> conds() {
        return List.of(new ConversationFocus.Condition("C1", new Sentence("U1.D1", C1), UNIT.title()),
                new ConversationFocus.Condition("C2", new Sentence("U1.D2", C2), UNIT.title()));
    }

    static ConversationFocus.Condition cond(int i) {
        return conds().get(i);
    }

    @Test
    void falhaDeProtocoloNaoAlteraAMemoria() {
        java.util.Map<String, ConversationFocus.Remembered> memory = new java.util.HashMap<>();
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"POR_ESCLARECER","excerto":""},
                  {"id":"C2","estado":"RESPONDIDA","excerto":"Não exerci nenhum direito de prazo superior"}],
                 "nao_abrange":[7]}""";
        assertThat(focus().focus(List.of(UNIT), conversation(), memory)).isEmpty();
        assertThat(memory).isEmpty();
    }

    @Test
    void memoriaSemProvaValidaNaVezSeguinteEDescartada() {
        java.util.Map<String, ConversationFocus.Remembered> memory = new java.util.HashMap<>();
        memory.put(C2, new ConversationFocus.Remembered("frase que não existe nas mensagens", 2));
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"POR_ESCLARECER","excerto":""},
                  {"id":"C2","estado":"POR_ESCLARECER","excerto":""}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), conversation(), memory).orElseThrow();
        assertThat(f.conditions().get(1).state()).isEqualTo(ConditionState.POR_ESCLARECER);
        assertThat(memory).isEmpty();
    }

    @Test
    void ressalvaSemMarcaAssinaladaPeloModeloNuncaEOmitida() {
        // Revisão da Entrega 4 (BLOCKER): uma ressalva sem marca reconhecida podia desaparecer da resposta.
        modelReply = """
                {"frases":["U1.S1"],"condicoes":[
                  {"id":"C1","estado":"ALHEIA","excerto":""},{"id":"C2","estado":"ALHEIA","excerto":""}],
                 "nao_abrange":[],"outras_ressalvas":["U1.D3"]}""";
        Focused f = focus().focus(List.of(UNIT), conversation()).orElseThrow();
        assertThat(f.reply()).contains("«A conservação faz-se em boa ordem.»");
        assertThat(ConversationFocus.isCondition("Aplica-se apenas aos sujeitos passivos residentes.")).isTrue();
        assertThat(ConversationFocus.isCondition("As situações fora do prazo dependem do regime aplicável.")).isTrue();
        modelReply = """
                {"frases":[],"condicoes":[{"id":"C1","estado":"ALHEIA","excerto":""},
                  {"id":"C2","estado":"ALHEIA","excerto":""}],"nao_abrange":[],"outras_ressalvas":["U9.D1"]}""";
        assertThat(focus().focus(List.of(UNIT), conversation())).isEmpty(); // frase inexistente: fora do protocolo
    }

    @Test
    void todasAsFrasesDoDesenvolvimentoAparecemSempre() {
        // Revisão da Entrega 4 (BLOCKER, verificação): garantia estrutural, independente das marcas e do modelo.
        modelReply = """
                {"frases":[],"condicoes":[{"id":"C1","estado":"ALHEIA","excerto":""},
                  {"id":"C2","estado":"ALHEIA","excerto":""}],"nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), conversation()).orElseThrow();
        for (Sentence x : ConversationFocus.split("U1.D", DEVELOPMENT)) {
            assertThat(occurrences(f.reply(), x.text())).as(x.text()).isEqualTo(1);
        }
    }

    @Test
    void incertezaOuPerguntaIndirectaNaoEDeclaracaoDeFacto() {
        assertThat(ConversationFocus.inQuestion("exerci um direito de prazo superior",
                "Não sei se exerci um direito de prazo superior.")).isTrue();
        assertThat(ConversationFocus.inQuestion("o titular exerceu um direito de prazo superior",
                "Gostaria de saber se o titular exerceu um direito de prazo superior.")).isTrue();
        assertThat(ConversationFocus.inQuestion("Não exerci nenhum direito de prazo superior",
                "Não exerci nenhum direito de prazo superior. Posso destruí-los?")).isFalse();
    }

    @Test
    void todasAsCondicoesRespondidasAssinalaSemConcluir() {
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"RESPONDIDA","excerto":"nenhum direito"},
                  {"id":"C2","estado":"RESPONDIDA","excerto":"Não exerci nenhum direito de prazo superior"}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), conversation()).orElseThrow();
        assertThat(f.conditions().get(0).state()).isEqualTo(ConditionState.POR_ESCLARECER); // «nenhum direito» é de C2
        assertThat(f.reply()).doesNotContain(ConversationFocus.ALL_ANSWERED_NOTICE);
        List<UserMessage> more = new ArrayList<>(conversation());
        more.add(new UserMessage(3, "Não há nenhuma disposição especial com outro prazo."));
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"RESPONDIDA","excerto":"Não há nenhuma disposição especial com outro prazo"},
                  {"id":"C2","estado":"RESPONDIDA","excerto":"Não exerci nenhum direito de prazo superior"}],
                 "nao_abrange":[]}""";
        Focused g = focus().focus(List.of(UNIT), more).orElseThrow();
        assertThat(g.reply()).contains(ConversationFocus.ALL_ANSWERED_NOTICE).doesNotContain("pode destruir");
    }

    @Test
    void oQueOUtilizadorDisseSoComExcertoLiteralSenaoFicaPorEsclarecer() {
        modelReply = """
                {"frases":[],"condicoes":[
                  {"id":"C1","estado":"RESPONDIDA","excerto":"não há disposição especial"},
                  {"id":"C2","estado":"RESPONDIDA","excerto":"o titular não exerceu direitos"}],
                 "nao_abrange":[]}""";
        Focused f = focus().focus(List.of(UNIT), conversation()).orElseThrow();
        assertThat(f.conditions()).allSatisfy(c -> assertThat(c.state()).isEqualTo(ConditionState.POR_ESCLARECER));
        assertThat(f.reply()).doesNotContain("sobre isto, indicou");
    }

    @Test
    void parteNaoTratadaSoComoExcertoDaPerguntaActual() {
        modelReply = """
                {"frases":["U1.S1"],"condicoes":[
                  {"id":"C1","estado":"ALHEIA","excerto":""},{"id":"C2","estado":"ALHEIA","excerto":""}],
                 "nao_abrange":["Posso destruí-los","pode destruir tudo"]}""";
        Focused f = focus().focus(List.of(UNIT), conversation()).orElseThrow();
        assertThat(f.notCovered()).containsExactly("Posso destruí-los");
        assertThat(f.reply()).contains(ConversationFocus.NOT_COVERED_HEADING + "\n- «Posso destruí-los»")
                .contains(ConversationFocus.OTHER_CONDITIONS_HEADING); // ressalvas nunca omitidas
    }

    @Test
    void foraDoProtocoloOuIndisponivelMantemARespostaIntegral() {
        for (String bad : List.of("não é JSON", "{\"frases\":[\"U9.S1\"],\"condicoes\":[],\"nao_abrange\":[]}",
                "{\"frases\":[],\"condicoes\":[{\"id\":\"C1\",\"estado\":\"ALHEIA\",\"excerto\":\"\"}],"
                        + "\"nao_abrange\":[]}",
                "{\"frases\":[],\"condicoes\":[],\"nao_abrange\":[],\"conclusao\":\"pode\"}",
                "{\"frases\":[],\"condicoes\":[{\"id\":\"C1\",\"estado\":\"CUMPRIDA\",\"excerto\":\"\"},"
                        + "{\"id\":\"C2\",\"estado\":\"ALHEIA\",\"excerto\":\"\"}],\"nao_abrange\":[]}")) {
            modelReply = bad;
            assertThat(focus().focus(List.of(UNIT), conversation())).as(bad).isEmpty();
        }
        modelReply = null;
        assertThat(focus().focus(List.of(UNIT), conversation())).isEqualTo(Optional.empty());
    }
}
