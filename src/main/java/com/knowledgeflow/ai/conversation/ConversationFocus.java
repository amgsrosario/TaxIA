package com.knowledgeflow.ai.conversation;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgeflow.ai.AIRequest;
import com.knowledgeflow.ai.AIResponse;
import com.knowledgeflow.ai.AIService;
import com.knowledgeflow.ai.grounding.GovernedComposer;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * M1 — resposta orientada à pergunta, fiel ao conhecimento validado sem o reproduzir por inteiro.
 * <p>
 * Depois do percurso governado (que decide que unidades são pertinentes e verifica-as), esta etapa responde à
 * <b>pergunta efectivamente colocada</b> na vez actual da conversa:
 * <ul>
 *   <li>o texto validado é dividido em frases (cada uma é um excerto exacto do texto guardado);</li>
 *   <li>as <b>condições e ressalvas</b> do texto são identificadas de forma determinística (marcas como «se»,
 *       «sempre que», «desde que», «salvo», «sem prejuízo»): não são escolhidas pelo modelo, para que nenhuma
 *       possa ser omitida, e nenhuma é criada — são frases do próprio texto validado;</li>
 *   <li>o modelo <b>só classifica</b>: que frases respondem ao que se pergunta agora; para cada condição, se o
 *       utilizador já disse algo sobre ela (com excerto literal das suas mensagens) ou se fica por esclarecer; que
 *       partes da pergunta o texto não trata (excertos literais da pergunta);</li>
 *   <li>o KnowledgeFlow <b>compõe</b>: frases literais, condições literais com o que o utilizador disse, nas suas
 *       palavras, e o que falta confirmar. Não há conclusão própria nem condição nova.</li>
 * </ul>
 * Qualquer falha (modelo indisponível, resposta fora do protocolo, nenhuma frase utilizável) devolve vazio: a vez
 * mantém a resposta integral do percurso governado.
 */
@Component
public class ConversationFocus {

    private static final Logger log = LoggerFactory.getLogger(ConversationFocus.class);

    public enum ConditionState { RESPONDIDA, POR_ESCLARECER, ALHEIA }

    /** Frase do texto validado: excerto exacto [start, end) do campo. */
    public record Sentence(String id, String text) {}

    public record UserMessage(int turn, String text) {}

    /** Condição ou ressalva: frase do texto validado, com o título da unidade a que pertence. */
    public record Condition(String id, Sentence sentence, String unitTitle) {}

    public record ConditionAssessment(Condition condition, ConditionState state, String userExcerpt, Integer turn) {}

    /** O que o utilizador já disse sobre uma condição, no tema actual (chave: texto da condição). */
    public record Remembered(String userExcerpt, int turn) {}

    public record Focused(String reply, List<String> answerSentenceIds, List<ConditionAssessment> conditions,
            List<String> notCovered) {}

    static final String SYSTEM_PROMPT = """
            Tarefa de CLASSIFICAÇÃO. Não redijas nenhuma resposta ao utilizador.
            Recebes MENSAGENS de um utilizador numa conversa (V1, V2, …; a última é a PERGUNTA ACTUAL), FRASES de
            conhecimento validado (U1.S1 = síntese, U1.D1 = desenvolvimento, …) e CONDIÇÕES (C1, C2, …), que são
            frases desse texto com condições ou ressalvas. Usa apenas o texto fornecido; não uses conhecimento próprio.
            "frases": os identificadores das frases que respondem ao que a PERGUNTA ACTUAL pede, tendo em conta as
            mensagens anteriores; no máximo 4; não repitas frases com o mesmo conteúdo (por exemplo, a mesma regra na
            síntese e no desenvolvimento); [] se nenhuma responder.
            "condicoes": cada condição C1…Cn exactamente uma vez, com "estado":
            - RESPONDIDA: o utilizador disse, nalguma mensagem, algo sobre essa condição; "excerto" é esse trecho,
              copiado literalmente de uma mensagem (excerto contínuo, sem mudar palavras);
            - POR_ESCLARECER: a condição interessa à pergunta e o utilizador ainda nada disse sobre ela;
            - ALHEIA: a condição não interessa ao que se pergunta.
            Nos estados POR_ESCLARECER e ALHEIA, "excerto" é "". Não avalies se a condição se cumpre.
            Se a PERGUNTA ACTUAL pergunta que informação falta para responder ao caso, é respondida pelas
            condições: as que o utilizador ainda não respondeu são POR_ESCLARECER e a pergunta não vai para
            "nao_abrange".
            "nao_abrange": partes da PERGUNTA ACTUAL de que nenhuma frase trata, copiadas literalmente da PERGUNTA
            ACTUAL como excerto contínuo; [] se nada ficar por abranger.
            "outras_ressalvas": identificadores de frases do DESENVOLVIMENTO que limitam, restringem ou condicionam a
            aplicação do conhecimento e que não estão na lista de CONDIÇÕES; [] se não houver.
            Responde exclusivamente com UM objecto JSON, sem texto antes ou depois:
            {"frases":["U1.S1"],"condicoes":[{"id":"C1","estado":"POR_ESCLARECER","excerto":""}],"nao_abrange":[],
             "outras_ressalvas":[]}
            """;

    static final String ANSWER_HEADING = "**Resposta à sua pergunta, nas palavras do conhecimento validado**";
    static final String CONDITIONS_HEADING = "**Condições e ressalvas do conhecimento validado**";
    static final String TO_CONFIRM = "_— falta confirmar no seu caso_";
    static final String ALL_ANSWERED_NOTICE = "_Indicou, para cada condição e ressalva deste texto validado, a situação"
            + " do seu caso. A conclusão para o caso concreto não é tirada automaticamente._";
    static final String OTHER_CONDITIONS_HEADING = "**Outras ressalvas do mesmo texto validado:**";
    static final String NOT_COVERED_HEADING = "**O conhecimento validado não trata de:**";
    static final String REMAINDER_HEADING = "**Restante texto do desenvolvimento validado** _(não seleccionado para esta"
            + " pergunta; mostrado para que nenhuma condição ou ressalva fique omitida)_";
    static final String NO_ANSWER_SENTENCE = "_Nenhuma frase do conhecimento validado responde directamente a esta"
            + " pergunta._";
    static final String MATCHING_NOTICE = "_As frases foram escolhidas automaticamente e a relação entre o que indicou"
            + " e as condições do texto validado não constitui verificação do caso concreto._";

    private static final Set<String> TOP_LEVEL = Set.of("frases", "condicoes", "nao_abrange", "outras_ressalvas");
    private static final Set<String> CONDITION_FIELDS = Set.of("id", "estado", "excerto");
    private static final int MAX_ANSWER_SENTENCES = 4;
    private static final int MAX_NOT_COVERED = 3;
    private static final Pattern FENCE = Pattern.compile("^```(?:json)?\\s*\\n(.*)\\n```$", Pattern.DOTALL);
    /** Fim de frase: pontuação final seguida de espaço e de maiúscula, aspas ou parêntese. */
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?](?=\\s+[\\p{Lu}«(\"])");
    private static final Set<String> ABBREVIATIONS = Set.of("art", "arts", "n", "al", "als", "cfr", "ss", "p", "pp",
            "ex", "sr", "sra", "dr", "dra", "etc", "proc", "dl", "num", "v");
    /**
     * Marcas de condição ou ressalva (minúsculas, sem acentos, hífenes mantidos: «mantém-se» não é «se»). O «se»
     * condicional só conta no início da frase ou depois de vírgula, ponto e vírgula ou «e»/«mas» («, se outro prazo»).
     */
    private static final Pattern CONDITION_MARK = Pattern.compile(
            "(^|[,;]\\s*|\\s(e|mas)\\s)se\\s|(^|\\s)(sempre que|desde que|salvo|excepto|exceto|sem prejuizo|a menos que"
                    + "|na condicao de|apenas|exclusivamente|unicamente|com excepcao|com excecao|nos casos em que"
                    + "|nao se aplica|nao e aplicavel|so (?:quando|se|nos casos|e aplicavel)|dependem? d[aoe]s?"
                    + "|sujeit[oa]s? a|condicionad[oa]s?)(\\s|$)");

    private final AIService ai;
    private final ObjectMapper strict;

    public ConversationFocus(AIService ai, ObjectMapper objectMapper) {
        this.ai = ai;
        this.strict = objectMapper.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /**
     * @param published unidades publicadas pelo percurso governado (pertinentes e verificadas), pela ordem dele
     * @param messages  mensagens do utilizador no tema actual; a última é a pergunta actual
     */
    public Optional<Focused> focus(List<RetrievedCase> published, List<UserMessage> messages) {
        return focus(published, messages, new java.util.HashMap<>());
    }

    /**
     * @param memory o que o utilizador já disse sobre cada condição no tema (lido e actualizado): uma resposta dada
     *               numa vez anterior não se perde porque o modelo, nesta vez, não a voltou a assinalar
     */
    public Optional<Focused> focus(List<RetrievedCase> published, List<UserMessage> messages,
            Map<String, Remembered> memory) {
        if (published.isEmpty() || messages.isEmpty()) return Optional.empty();
        Map<String, Sentence> sentences = new LinkedHashMap<>();
        List<Condition> conditions = new ArrayList<>();
        for (int u = 0; u < published.size(); u++) {
            RetrievedCase c = published.get(u);
            String unit = "U" + (u + 1);
            List<Sentence> summary = split(unit + ".S", c.shortAnswer());
            List<Sentence> development = split(unit + ".D", c.content());
            summary.forEach(s -> sentences.put(s.id(), s));
            development.forEach(s -> sentences.put(s.id(), s));
            // Condições: do desenvolvimento (o texto completo); da síntese só quando não há desenvolvimento.
            for (Sentence s : development.isEmpty() ? summary : development) {
                if (isCondition(s.text())) conditions.add(new Condition("C" + (conditions.size() + 1), s, c.title()));
            }
        }
        if (sentences.isEmpty()) return Optional.empty();
        String prompt = userPrompt(published, sentences, conditions, messages);
        AIResponse response;
        try {
            response = ai.complete(new AIRequest(SYSTEM_PROMPT, prompt));
        } catch (RuntimeException e) {
            log.warn("M1 resposta orientada indisponível: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
        Optional<Focused> f = parse(response == null ? null : response.content(), sentences, conditions, messages,
                published, memory);
        if (f.isEmpty()) log.warn("M1 resposta orientada fora do protocolo: resposta integral mantida");
        return f;
    }

    static boolean isCondition(String sentence) {
        String n = Normalizer.normalize(sentence == null ? "" : sentence, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9,;\\- ]", " ").replaceAll("\\s+", " ").trim();
        return CONDITION_MARK.matcher(n).find();
    }

    /** Divide um campo em frases; cada frase é um excerto exacto do texto (sem espaços nas pontas). */
    static List<Sentence> split(String prefix, String text) {
        List<Sentence> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        for (String paragraph : text.split("\\n\\s*\\n|\\n")) {
            int start = 0;
            Matcher m = SENTENCE_END.matcher(paragraph);
            while (m.find()) {
                int end = m.end();
                if (abbreviationBefore(paragraph, m.start())) continue;
                add(out, prefix, paragraph.substring(start, end));
                start = end;
            }
            add(out, prefix, paragraph.substring(start));
        }
        return out;
    }

    private static void add(List<Sentence> out, String prefix, String raw) {
        String s = raw.strip();
        if (!s.isEmpty()) out.add(new Sentence(prefix + (out.size() + 1), s));
    }

    private static boolean abbreviationBefore(String text, int dot) {
        int i = dot;
        while (i > 0 && Character.isLetter(text.charAt(i - 1))) i--;
        String word = text.substring(i, dot).toLowerCase(Locale.ROOT);
        return ABBREVIATIONS.contains(word) || (word.length() == 1 && Character.isUpperCase(text.charAt(i)));
    }

    static String userPrompt(List<RetrievedCase> published, Map<String, Sentence> sentences, List<Condition> conditions,
            List<UserMessage> messages) {
        StringBuilder sb = new StringBuilder("MENSAGENS DO UTILIZADOR:\n");
        for (int i = 0; i < messages.size(); i++) {
            boolean last = i == messages.size() - 1;
            sb.append('V').append(i + 1).append(last ? " (PERGUNTA ACTUAL): " : ": ")
                    .append(messages.get(i).text()).append('\n');
        }
        for (int u = 0; u < published.size(); u++) {
            String unit = "U" + (u + 1);
            sb.append("\nUNIDADE ").append(unit).append(" — ").append(published.get(u).title()).append('\n');
            sentences.values().stream().filter(s -> s.id().startsWith(unit + "."))
                    .forEach(s -> sb.append(s.id()).append(": ").append(s.text()).append('\n'));
        }
        sb.append("\nCONDIÇÕES:\n");
        if (conditions.isEmpty()) sb.append("(nenhuma)\n");
        conditions.forEach(c -> sb.append(c.id()).append(" (").append(c.sentence().id()).append("): ")
                .append(c.sentence().text()).append('\n'));
        return sb.toString();
    }

    Optional<Focused> parse(String content, Map<String, Sentence> sentences, List<Condition> conditions,
            List<UserMessage> messages, List<RetrievedCase> published) {
        return parse(content, sentences, conditions, messages, published, new java.util.HashMap<>());
    }

    Optional<Focused> parse(String content, Map<String, Sentence> sentences, List<Condition> conditions,
            List<UserMessage> messages, List<RetrievedCase> published, Map<String, Remembered> memory) {
        if (content == null || content.isBlank()) return Optional.empty();
        String text = content.strip();
        Matcher fence = FENCE.matcher(text);
        if (fence.matches()) text = fence.group(1).strip();
        JsonNode root;
        try {
            root = strict.readTree(text);
        } catch (Exception e) {
            return Optional.empty();
        }
        if (root == null || !root.isObject()) return Optional.empty();
        for (Iterator<String> it = root.fieldNames(); it.hasNext(); ) {
            if (!TOP_LEVEL.contains(it.next())) return Optional.empty();
        }
        JsonNode frases = root.get("frases");
        JsonNode conds = root.get("condicoes");
        JsonNode notCov = root.get("nao_abrange");
        JsonNode extra = root.get("outras_ressalvas");
        if (frases == null || !frases.isArray() || conds == null || !conds.isArray() || notCov == null
                || !notCov.isArray() || (extra != null && !extra.isArray())) {
            return Optional.empty();
        }
        Set<String> chosen = new LinkedHashSet<>();
        for (JsonNode f : frases) {
            if (!f.isTextual() || !sentences.containsKey(f.asText())) return Optional.empty();
            chosen.add(f.asText());
        }
        if (chosen.size() > MAX_ANSWER_SENTENCES) return Optional.empty();

        Map<String, Condition> byId = new LinkedHashMap<>();
        conditions.forEach(c -> byId.put(c.id(), c));
        Map<String, ConditionAssessment> assessed = new LinkedHashMap<>();
        for (JsonNode c : conds) {
            if (!c.isObject()) return Optional.empty();
            for (Iterator<String> it = c.fieldNames(); it.hasNext(); ) {
                if (!CONDITION_FIELDS.contains(it.next())) return Optional.empty();
            }
            JsonNode id = c.get("id");
            JsonNode st = c.get("estado");
            JsonNode ex = c.get("excerto");
            if (id == null || !id.isTextual() || st == null || !st.isTextual() || ex == null || !ex.isTextual()) {
                return Optional.empty();
            }
            Condition cond = byId.get(id.asText());
            if (cond == null || assessed.containsKey(cond.id())) return Optional.empty();
            ConditionState state;
            try {
                state = ConditionState.valueOf(st.asText());
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
            String excerpt = null;
            Integer turn = null;
            if (state == ConditionState.RESPONDIDA) {
                // O que o utilizador disse só é mostrado nas suas próprias palavras: excerto literal de uma mensagem.
                for (int i = messages.size() - 1; i >= 0 && excerpt == null; i--) {
                    String e = GovernedComposer.questionExcerpt(ex.asText().strip(), messages.get(i).text());
                    if (e != null) {
                        excerpt = e;
                        turn = messages.get(i).turn();
                    }
                }
                // Coerência determinística: o que disse tem de ter mais termos em comum com esta condição do que com
                // qualquer outra (evita atribuir uma resposta à condição errada).
                if (excerpt != null && (!bestMatch(excerpt, cond, conditions)
                        || inQuestion(excerpt, messageOf(turn, messages)))) excerpt = null;
                // Sem excerto verificável, não se afirma que o utilizador respondeu: fica por esclarecer.
                if (excerpt == null) {
                    state = ConditionState.POR_ESCLARECER;
                    turn = null;
                }
            }
            assessed.put(cond.id(), new ConditionAssessment(cond, state, excerpt, turn));
        }
        if (!assessed.keySet().equals(byId.keySet())) return Optional.empty();
        String current = messages.get(messages.size() - 1).text();
        List<String> notCovered = new ArrayList<>();
        for (JsonNode n : notCov) {
            if (!n.isTextual()) return Optional.empty();
            String e = GovernedComposer.questionExcerpt(n.asText().strip(), current);
            if (e != null && !notCovered.contains(e) && notCovered.size() < MAX_NOT_COVERED) notCovered.add(e);
        }
        // Ressalvas assinaladas pelo modelo que as marcas não apanharam: só acrescentam frases literais do
        // desenvolvimento à lista (nunca retiram); são mostradas como ressalvas, sem atribuição ao utilizador.
        List<Condition> all = new ArrayList<>(conditions);
        Set<String> conditionSentences = new HashSet<>();
        conditions.forEach(c -> conditionSentences.add(c.sentence().id()));
        for (JsonNode x : extra == null ? strict.createArrayNode() : extra) {
            if (!x.isTextual() || !sentences.containsKey(x.asText())) return Optional.empty();
            String sid = x.asText();
            if (!sid.contains(".D") && !sid.contains(".S")) return Optional.empty();
            if (conditionSentences.add(sid)) {
                Condition added = new Condition("C" + (all.size() + 1), sentences.get(sid),
                        titleOf(sid, published));
                all.add(added);
                assessed.put(added.id(), new ConditionAssessment(added, ConditionState.ALHEIA, null, null));
            }
        }

        // Validação concluída: só agora a memória do tema é lida e actualizada. Uma resposta lembrada é verificada
        // de novo (excerto ainda literal numa mensagem do tema, mesma prova determinística, não interrogativa).
        for (Map.Entry<String, ConditionAssessment> e : assessed.entrySet()) {
            ConditionAssessment a = e.getValue();
            String key = a.condition().sentence().text();
            if (a.state() == ConditionState.RESPONDIDA) {
                memory.put(key, new Remembered(a.userExcerpt(), a.turn()));
            } else if (memory.containsKey(key)) {
                Remembered r = memory.get(key);
                String msg = messageOf(r.turn(), messages);
                if (msg != null && msg.contains(r.userExcerpt()) && bestMatch(r.userExcerpt(), a.condition(), conditions)
                        && !inQuestion(r.userExcerpt(), msg)) {
                    e.setValue(new ConditionAssessment(a.condition(), ConditionState.RESPONDIDA, r.userExcerpt(),
                            r.turn()));
                } else {
                    memory.remove(key);
                }
            }
        }
        List<ConditionAssessment> list = List.copyOf(assessed.values());
        return Optional.of(new Focused(compose(published, sentences, chosen, list, notCovered),
                List.copyOf(chosen), list, List.copyOf(notCovered)));
    }

    static String compose(List<RetrievedCase> published, Map<String, Sentence> sentences, Set<String> chosen,
            List<ConditionAssessment> conditions, List<String> notCovered) {
        Map<String, ConditionAssessment> bySentence = new LinkedHashMap<>();
        conditions.forEach(c -> bySentence.put(c.condition().sentence().id(), c));

        // Frases da resposta, cada conteúdo uma só vez: uma frase que repete uma condição é substituída pelo texto
        // completo da condição (que traz a ressalva); uma frase que repete outra já mostrada não se repete.
        List<String> shown = new ArrayList<>();
        Set<String> shownConditions = new HashSet<>();
        List<String> answer = new ArrayList<>();
        for (String id : chosen) {
            Sentence s = sentences.get(id);
            ConditionAssessment cond = bySentence.get(id);
            if (cond == null) {
                cond = conditions.stream().filter(c -> containment(s.text(), c.condition().sentence().text()) >= 0.6)
                        .findFirst().orElse(null);
            }
            if (cond != null) {
                if (!shownConditions.add(cond.condition().id())) continue;
                answer.add("> " + cond.condition().sentence().text() + status(cond, "\n> "));
                shown.add(cond.condition().sentence().text());
                continue;
            }
            if (shown.stream().anyMatch(t -> containment(s.text(), t) >= 0.6)) continue;
            answer.add("> " + s.text());
            shown.add(s.text());
        }
        List<String> parts = new ArrayList<>();
        List<ConditionAssessment> relevant = conditions.stream()
                .filter(c -> c.state() != ConditionState.ALHEIA && !shownConditions.contains(c.condition().id()))
                .toList();
        if (!answer.isEmpty()) {
            parts.add(ANSWER_HEADING);
            parts.add(String.join("\n>\n", answer));
        } else if (relevant.isEmpty()) {
            parts.add(NO_ANSWER_SENTENCE);
        }
        if (!relevant.isEmpty()) {
            parts.add(CONDITIONS_HEADING + "\n" + String.join("\n", relevant.stream()
                    .map(c -> "- «" + c.condition().sentence().text() + "»" + status(c, "\n  ")).toList()));
        }
        List<String> others = conditions.stream()
                .filter(c -> c.state() == ConditionState.ALHEIA && !shownConditions.contains(c.condition().id()))
                .map(c -> "- «" + c.condition().sentence().text() + "»").toList();
        if (!others.isEmpty()) parts.add(OTHER_CONDITIONS_HEADING + "\n" + String.join("\n", others));
        if (!notCovered.isEmpty()) {
            parts.add(NOT_COVERED_HEADING + "\n" + String.join("\n", notCovered.stream()
                    .map(n -> "- «" + n + "»").toList()));
        }
        // Garantia estrutural: todas as frases do desenvolvimento validado aparecem na resposta, nas condições, nas
        // ressalvas ou aqui. Não depende das marcas nem do modelo (a síntese resume o desenvolvimento).
        Set<String> displayed = new HashSet<>(shown);
        conditions.forEach(c -> displayed.add(c.condition().sentence().text()));
        for (int u = 0; u < published.size(); u++) {
            String prefix = "U" + (u + 1) + ".D";
            boolean hasDevelopment = sentences.keySet().stream().anyMatch(k -> k.startsWith(prefix));
            String own = hasDevelopment ? prefix : "U" + (u + 1) + ".S";
            List<String> rest = sentences.values().stream().filter(x -> x.id().startsWith(own))
                    .map(Sentence::text).filter(t -> !displayed.contains(t)).toList();
            if (!rest.isEmpty()) {
                parts.add(REMAINDER_HEADING + (published.size() > 1 ? " — «" + published.get(u).title() + "»" : "")
                        + "\n" + String.join("\n", rest.stream().map(t -> "- " + t).toList()));
            }
        }
        // Só quando todas as condições do texto têm resposta do utilizador (uma condição julgada alheia à pergunta
        // também não foi respondida): a linha não pode sugerir que nada falta.
        if (!conditions.isEmpty() && conditions.stream().allMatch(c -> c.state() == ConditionState.RESPONDIDA)) {
            parts.add(ALL_ANSWERED_NOTICE);
        }
        List<String> provenance = published.stream().map(u -> "«" + u.title() + "»"
                + (u.unitVersion() == null ? "" : ", versão " + u.unitVersion())).toList();
        parts.add("_Excertos literais de " + String.join("; ", provenance)
                + ". O texto integral validado acompanha esta resposta._");
        parts.add(MATCHING_NOTICE);
        return String.join("\n\n", parts);
    }

    private static String status(ConditionAssessment c, String lead) {
        return switch (c.state()) {
            case RESPONDIDA -> lead + "_— sobre isto, indicou: «" + c.userExcerpt() + "» (vez " + c.turn() + ")_";
            case POR_ESCLARECER -> lead + TO_CONFIRM;
            case ALHEIA -> "";
        };
    }

    private static final Set<String> STOP = Set.of("para", "pelo", "pela", "pelos", "pelas", "como", "com", "sem", "que",
            "qual", "quais", "esse", "essa", "esses", "essas", "este", "esta", "isso", "isto", "seja", "sejam", "mais",
            "menos", "sobre", "entre", "todos", "todas", "deve", "devem", "pode", "podem", "caso", "quando", "onde");

    /** Termos significativos (sem acentos, minúsculas, sem palavras curtas nem vazias), reduzidos a 5 letras. */
    static Set<String> terms(String text) {
        String n = Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
        Set<String> out = new HashSet<>();
        for (String w : n.split("[^a-z0-9]+")) {
            if (w.length() < 4 || STOP.contains(w)) continue;
            out.add(w.length() > 5 ? w.substring(0, 5) : w);
        }
        return out;
    }

    /** Proporção dos termos do texto mais curto que estão no outro. */
    static double containment(String a, String b) {
        Set<String> x = terms(a);
        Set<String> y = terms(b);
        if (x.isEmpty() || y.isEmpty()) return 0;
        long common = x.stream().filter(y::contains).count();
        return (double) common / Math.min(x.size(), y.size());
    }

    private static final Pattern UNCERTAIN = Pattern.compile("\\b(nao sei|desconheco|nao tenho a certeza|nao tenho certeza"
            + "|talvez|duvida|gostaria de saber|queria saber|pergunto se|sera que|nao e claro|nao esta claro)\\b");

    static String messageOf(Integer turn, List<UserMessage> messages) {
        if (turn == null) return null;
        return messages.stream().filter(m -> m.turn() == turn).map(UserMessage::text).findFirst().orElse(null);
    }

    /** O excerto está numa frase interrogativa da mensagem: uma pergunta não é a declaração de um facto. */
    static boolean inQuestion(String excerpt, String message) {
        if (message == null) return true;
        int at = message.indexOf(excerpt);
        if (at < 0) return true;
        int end = at + excerpt.length();
        int start = at;
        while (start > 0 && ".!?".indexOf(message.charAt(start - 1)) < 0) start--;
        while (end < message.length() && ".!?".indexOf(message.charAt(end)) < 0) end++;
        if (end < message.length() && message.charAt(end) == '?') return true;
        // Incerteza ou pergunta indirecta na mesma frase: não é a declaração de um facto.
        String sentence = Normalizer.normalize(message.substring(start, end), Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
        return UNCERTAIN.matcher(sentence).find();
    }

    private static String titleOf(String sentenceId, List<RetrievedCase> published) {
        int u = Integer.parseInt(sentenceId.substring(1, sentenceId.indexOf('.'))) - 1;
        return u >= 0 && u < published.size() ? published.get(u).title() : "";
    }

    /**
     * Termos distintivos de uma condição: os seus, sem os do assunto da unidade (o título) nem os que partilha com
     * as outras condições. «documentos de 2015» não responde a uma ressalva só por esta falar de documentos.
     */
    static Set<String> distinctive(Condition cond, List<Condition> all) {
        Set<String> t = new HashSet<>(terms(cond.sentence().text()));
        t.removeAll(terms(cond.unitTitle()));
        for (Condition other : all) {
            if (!other.id().equals(cond.id())) t.removeAll(terms(other.sentence().text()));
        }
        return t;
    }

    /**
     * O excerto partilha termos distintivos com a condição — pelo menos dois, quando a condição tem dois ou mais — e
     * mais do que com os de qualquer outra. Uma coincidência de um só termo não basta para atribuir uma resposta.
     */
    static boolean bestMatch(String excerpt, Condition cond, List<Condition> all) {
        Set<String> e = terms(excerpt);
        Set<String> own = distinctive(cond, all);
        long mine = own.stream().filter(e::contains).count();
        if (mine == 0 || (own.size() >= 2 && mine < 2)) return false;
        for (Condition other : all) {
            if (other.id().equals(cond.id())) continue;
            long theirs = distinctive(other, all).stream().filter(e::contains).count();
            if (theirs >= mine) return false;
        }
        return true;
    }
}
