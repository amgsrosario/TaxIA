package com.knowledgeflow.ai.grounding;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Composição governada (KF-DEMO-PARCEIRO I2, aprovada experimentalmente para a demonstração de 23/12).
 * <p>
 * A inteligência artificial <b>compreende e classifica</b>: para cada unidade autorizada diz se é pertinente,
 * inaplicável à situação descrita ou não pertinente, se a síntese e o desenvolvimento divergem, que partes da
 * pergunta ficam por abranger e se a pergunta descreve uma situação concreta. <b>Não redige texto publicado.</b>
 * <p>
 * O KnowledgeFlow <b>compõe</b>: publica as unidades pertinentes completas (síntese e desenvolvimento validados,
 * sem cortes nem alterações), com linhas fixas que não afirmam verificação acima da demonstrada. Uma divergência
 * assinalada entre campos é mostrada, nunca resolvida. As indicações de matéria não abrangida só são aceites
 * quando reformulam a própria pergunta (sem números, artigos nem palavras que não estejam nela), para que não
 * introduzam interpretações ou conclusões.
 * <p>
 * A composição literal é uma etapa final substituível: a classificação é a parte reutilizável (por exemplo, por
 * uma composição redigida e sujeita à barreira de implicação).
 */
public class GovernedComposer {

    public enum Classification { PERTINENTE, INAPLICAVEL, NAO_PERTINENTE }

    public record UnitClassification(String id, Classification classification, boolean fieldsDiverge) {}

    /** Resultado da leitura estrita; {@code protocolError} não nulo = fora do protocolo. */
    public record Selection(List<UnitClassification> units, List<String> notCovered, List<String> notCoveredDropped,
            boolean concreteSituation, String protocolError) {

        static Selection failure(String error) {
            return new Selection(List.of(), List.of(), List.of(), false, error);
        }
    }

    public static final String SYSTEM_PROMPT = """
            Tarefa de CLASSIFICAÇÃO. Não redijas nenhuma resposta ao utilizador.
            Recebes uma PERGUNTA e UNIDADES de conhecimento validado (U1, U2, …), cada uma com SÍNTESE e
            DESENVOLVIMENTO. Usa apenas o texto fornecido; não uses conhecimento próprio.
            Para cada unidade, "classificacao":
            - PERTINENTE: o conteúdo da unidade responde, no todo ou em parte, ao que a pergunta pede;
            - INAPLICAVEL: trata do assunto, mas a pergunta descreve uma situação a que a unidade, pelas suas
              próprias condições ou âmbito, não se aplica;
            - NAO_PERTINENTE: não responde ao que é perguntado.
            Na dúvida, não escolhas PERTINENTE.
            "divergencia_campos": true só se a SÍNTESE e o DESENVOLVIMENTO da mesma unidade disserem coisas
            incompatíveis entre si (não basta um ter mais pormenor do que o outro).
            "nao_abrange": as partes do que a pergunta pede a que nenhuma unidade PERTINENTE responde, cada uma
            copiada literalmente da pergunta como excerto contínuo (sem mudar, acrescentar nem reordenar
            palavras); [] se nada ficar por abranger.
            "situacao_concreta": true se a pergunta descreve a situação concreta de uma pessoa ou entidade e pede
            uma conclusão para ela; false se pede informação sobre o regime em geral.
            Responde exclusivamente com UM objecto JSON, sem texto antes ou depois:
            {"unidades":[{"id":"U1","classificacao":"PERTINENTE|INAPLICAVEL|NAO_PERTINENTE","divergencia_campos":false}],
             "nao_abrange":[],"situacao_concreta":false}
            """;

    static final String SELECTION_NOTICE = "_A selecção da informação pertinente foi feita automaticamente._";
    static final String CONCRETE_SITUATION_NOTICE = "_A pergunta descreve uma situação concreta: a informação acima "
            + "expõe o regime e as condições de aplicação, cuja verificação no caso concreto não foi feita._";
    static final String DIVERGENCE_NOTICE = "_A síntese e o desenvolvimento desta informação não são inteiramente "
            + "coincidentes; ambos são apresentados tal como foram validados._";
    static final String NOT_COVERED_HEADING = "**Partes da pergunta que esta resposta não abrange:**";
    static final String SUMMARY_LABEL = "*Síntese validada*";
    static final String DEVELOPMENT_LABEL = "*Desenvolvimento validado*";
    static final String UNDISPLAYED_GAP_NOTICE = "_Foi identificada uma parte da pergunta que esta resposta "
            + "não abrange e que não é aqui reproduzida._";
    static final String UNDISPLAYED_FURTHER_GAP_NOTICE = "_Foi identificada outra parte da pergunta que esta "
            + "resposta não abrange e que não é aqui reproduzida._";

    /** Linha fixa para lacuna não reproduzida: «outra» só quando já foi apresentada alguma. */
    static String undisplayedGapNotice(List<String> shownNotCovered) {
        return shownNotCovered.isEmpty() ? UNDISPLAYED_GAP_NOTICE : UNDISPLAYED_FURTHER_GAP_NOTICE;
    }
    static final String NO_DEVELOPMENT = "_Sem desenvolvimento registado._";
    static final String NO_SUMMARY = "_Sem síntese registada._";
    static final String SEPARATOR = "---";

    private static final Set<String> TOP_LEVEL = Set.of("unidades", "nao_abrange", "situacao_concreta");
    private static final Set<String> UNIT_FIELDS = Set.of("id", "classificacao", "divergencia_campos");
    private static final int MAX_NOT_COVERED = 5;
    private static final int MAX_NOT_COVERED_LENGTH = 160;
    private static final Pattern FENCE = Pattern.compile("^```(?:json)?\\s*\\n(.*)\\n```$", Pattern.DOTALL);
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    private final ObjectMapper strictMapper;

    public GovernedComposer(ObjectMapper objectMapper) {
        this.strictMapper = objectMapper.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public static String unitId(int index) {
        return "U" + (index + 1);
    }

    public static String userPrompt(String question, List<RetrievedCase> units) {
        StringBuilder sb = new StringBuilder("PERGUNTA:\n").append(question).append("\n");
        for (int i = 0; i < units.size(); i++) {
            RetrievedCase u = units.get(i);
            sb.append("\nUNIDADE ").append(unitId(i)).append(" — ").append(u.title()).append('\n');
            sb.append("SÍNTESE:\n").append(blankToDash(u.shortAnswer())).append('\n');
            sb.append("DESENVOLVIMENTO:\n").append(blankToDash(u.content())).append('\n');
        }
        return sb.toString();
    }

    /**
     * Leitura estrita: um único objecto JSON (tolera-se apenas uma vedação de código à volta), sem chaves
     * duplicadas, desconhecidas ou em falta, com vocabulário fechado e com cada unidade U1…Un exactamente uma vez.
     */
    public Selection parse(String content, int unitCount, String question) {
        if (content == null || content.isBlank()) return Selection.failure("resposta vazia");
        String text = content.strip();
        var fence = FENCE.matcher(text);
        if (fence.matches()) text = fence.group(1).strip();
        JsonNode root;
        try {
            root = strictMapper.readTree(text);
        } catch (Exception e) {
            return Selection.failure("JSON inválido");
        }
        if (root == null || !root.isObject()) return Selection.failure("não é um objecto JSON");
        for (Iterator<String> it = root.fieldNames(); it.hasNext(); ) {
            if (!TOP_LEVEL.contains(it.next())) return Selection.failure("chave desconhecida");
        }
        JsonNode units = root.get("unidades");
        JsonNode notCovered = root.get("nao_abrange");
        JsonNode concrete = root.get("situacao_concreta");
        if (units == null || !units.isArray() || notCovered == null || !notCovered.isArray()
                || concrete == null || !concrete.isBoolean()) {
            return Selection.failure("estrutura incompleta");
        }
        Map<String, UnitClassification> byId = new LinkedHashMap<>();
        for (JsonNode u : units) {
            if (!u.isObject()) return Selection.failure("unidade não é objecto");
            for (Iterator<String> it = u.fieldNames(); it.hasNext(); ) {
                if (!UNIT_FIELDS.contains(it.next())) return Selection.failure("campo de unidade desconhecido");
            }
            JsonNode id = u.get("id");
            JsonNode cls = u.get("classificacao");
            JsonNode div = u.get("divergencia_campos");
            if (id == null || !id.isTextual() || cls == null || !cls.isTextual() || div == null || !div.isBoolean()) {
                return Selection.failure("unidade incompleta");
            }
            Classification c;
            try {
                c = Classification.valueOf(cls.asText());
            } catch (IllegalArgumentException e) {
                return Selection.failure("classificação fora do vocabulário");
            }
            if (byId.put(id.asText(), new UnitClassification(id.asText(), c, div.asBoolean())) != null) {
                return Selection.failure("unidade repetida");
            }
        }
        Set<String> expected = new HashSet<>();
        for (int i = 0; i < unitCount; i++) expected.add(unitId(i));
        if (!byId.keySet().equals(expected)) return Selection.failure("unidades em falta ou fora do conjunto autorizado");

        List<String> accepted = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        for (JsonNode item : notCovered) {
            if (!item.isTextual()) return Selection.failure("nao_abrange inválido");
            String s = item.asText().strip();
            if (s.isEmpty()) continue;
            String excerpt = questionExcerpt(s, question);
            if (excerpt != null && !accepted.contains(excerpt) && accepted.size() >= MAX_NOT_COVERED) {
                dropped.add(s); // acima do limite: assinalada por linha fixa
                continue;
            }
            if (excerpt != null && accepted.contains(excerpt)) continue; // repetição: já apresentada
            if (excerpt != null) accepted.add(excerpt);
            else dropped.add(s);
        }
        return new Selection(List.copyOf(byId.values()), List.copyOf(accepted), List.copyOf(dropped),
                concrete.asBoolean(), null);
    }

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final int MIN_EXCERPT_WORDS = 1;

    /**
     * Uma indicação de matéria não abrangida só é aceite se for um excerto contínuo da própria pergunta
     * (as mesmas palavras, pela mesma ordem, sem acrescentos). O que se publica é o excerto tal como está
     * escrito na pergunta, e nunca o texto do modelo: assim não pode introduzir interpretação, conclusão
     * nem inversão de sentido. Devolve {@code null} se a indicação não for um excerto.
     */
    public static String questionExcerpt(String item, String question) {
        if (item == null || question == null || item.length() > MAX_NOT_COVERED_LENGTH) return null;
        List<String> itemWords = new ArrayList<>();
        for (java.util.regex.Matcher m = WORD.matcher(item); m.find(); ) itemWords.add(normalize(m.group()));
        if (itemWords.size() < MIN_EXCERPT_WORDS) return null;
        List<String> qWords = new ArrayList<>();
        List<int[]> qSpans = new ArrayList<>();
        for (java.util.regex.Matcher m = WORD.matcher(question); m.find(); ) {
            qWords.add(normalize(m.group()));
            qSpans.add(new int[] {m.start(), m.end()});
        }
        for (int i = 0; i + itemWords.size() <= qWords.size(); i++) {
            if (qWords.subList(i, i + itemWords.size()).equals(itemWords)) {
                return question.substring(qSpans.get(i)[0], qSpans.get(i + itemWords.size() - 1)[1]);
            }
        }
        return null;
    }

    /** Texto publicado: as unidades pertinentes completas e as linhas fixas aplicáveis. */
    public static String compose(List<RetrievedCase> published, Map<RetrievedCase, Boolean> divergence,
            List<String> notCovered, boolean concreteSituation) {
        return compose(published, divergence, notCovered, false, concreteSituation);
    }

    /**
     * @param undisplayedGap o modelo indicou uma parte não abrangida que não pôde ser reproduzida como
     *     excerto literal: a lacuna é assinalada por linha fixa, nunca descartada em silêncio
     */
    public static String compose(List<RetrievedCase> published, Map<RetrievedCase, Boolean> divergence,
            List<String> notCovered, boolean undisplayedGap, boolean concreteSituation) {
        List<String> blocks = new ArrayList<>();
        for (RetrievedCase u : published) {
            List<String> parts = new ArrayList<>();
            parts.add("**" + u.title() + "**");
            // Reprodução literal e integral: os dois campos validados são sempre publicados, identificados,
            // exactamente como estão guardados (mesmo quando coincidem). Uma síntese não registada é
            // indicada por linha fixa.
            String development = u.content() == null ? "" : u.content();
            parts.add(SUMMARY_LABEL);
            parts.add(u.shortAnswer() == null || u.shortAnswer().isEmpty() ? NO_SUMMARY : u.shortAnswer());
            parts.add(DEVELOPMENT_LABEL);
            // A recuperação só autoriza unidades com technical_answer não nulo (RagSearchService), pelo que
            // o conteúdo é o desenvolvimento e nunca a síntese; um desenvolvimento vazio é indicado.
            parts.add(development.isEmpty() ? NO_DEVELOPMENT : development);
            boolean differ = u.shortAnswer() != null && !u.shortAnswer().equals(development);
            if (Boolean.TRUE.equals(divergence.get(u)) && differ) parts.add(DIVERGENCE_NOTICE);
            parts.add(provenance(u));
            blocks.add(String.join("\n\n", parts));
        }
        StringBuilder sb = new StringBuilder(String.join("\n\n" + SEPARATOR + "\n\n", blocks));
        if (!notCovered.isEmpty()) {
            sb.append("\n\n").append(NOT_COVERED_HEADING);
            notCovered.forEach(n -> sb.append("\n- «").append(n).append("»"));
        }
        if (undisplayedGap) sb.append("\n\n").append(undisplayedGapNotice(notCovered));
        if (concreteSituation) sb.append("\n\n").append(CONCRETE_SITUATION_NOTICE);
        sb.append("\n\n").append(SELECTION_NOTICE);
        return sb.toString();
    }

    static String provenance(RetrievedCase u) {
        return "_Informação validada reproduzida sem alteração: «" + u.title() + "»"
                + (u.unitVersion() == null ? "" : ", versão " + u.unitVersion()) + "._";
    }

    private static String blankToDash(String s) {
        return s == null || s.isBlank() ? "—" : s;
    }


    static String normalize(String text) {
        if (text == null) return "";
        String noAccents = MARKS.matcher(Normalizer.normalize(text, Normalizer.Form.NFD)).replaceAll("");
        return NON_ALNUM.matcher(noAccents.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
    }
}
