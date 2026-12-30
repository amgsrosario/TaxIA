package com.knowledgeflow.ai.conversation;

import com.knowledgeflow.ai.grounding.CompositionProperties;
import com.knowledgeflow.ai.grounding.GroundingProperties;
import com.knowledgeflow.ai.grounding.scope.ApplicabilityMarkerDetector;
import com.knowledgeflow.ai.grounding.scope.ConversationFacts;
import com.knowledgeflow.ai.grounding.scope.FiscalScope;
import com.knowledgeflow.ai.grounding.scope.FiscalScopeClassifier;
import com.knowledgeflow.ai.grounding.scope.FiscalScopeFilter;
import com.knowledgeflow.ai.grounding.scope.ScopeReason;
import com.knowledgeflow.knowledge.enums.ApplicabilityMarker;
import com.knowledgeflow.rag.RagSearchService;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import java.text.Normalizer;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * M1 — consulta governada conversacional (experimental).
 * <p>
 * Em cada vez da conversa, antes de qualquer resposta, distingue:
 * <ul>
 *   <li><b>insuficiência de conhecimento</b>: nenhuma unidade validada pertinente;</li>
 *   <li><b>insuficiência de factos</b>: há unidade pertinente, mas falta um facto que a sua regra de aplicabilidade
 *       exige (REQUIRES) — pergunta-se esse facto, em vez de responder ou de dar uma resposta-limite;</li>
 *   <li><b>inaplicabilidade</b>: a unidade pertinente está excluída pelos factos (EXCLUDES) ou exige um facto que o
 *       utilizador negou;</li>
 *   <li><b>resposta</b>: há unidade pertinente e aplicável com os factos conhecidos — segue para o percurso governado
 *       existente (composição, verificação, projecção), com os factos esclarecidos.</li>
 * </ul>
 * Os factos são só os do vocabulário validado de aplicabilidade ({@link ApplicabilityMarker}): não se introduzem
 * condições materiais. Cada facto tem estado: declarado (na pergunta), estabelecido (resposta a uma pergunta
 * complementar), negado, contraditado (afirmado e negado em vezes diferentes: deixa de contar e volta a ser perguntado)
 * ou por esclarecer. A recuperação de uma unidade não basta para a mobilizar: só segue se for aplicável.
 */
@Service
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);
    static final Duration TTL = Duration.ofHours(2);
    static final int MAX_CONVERSATIONS = 500;

    public enum FactState { DECLARED, ESTABLISHED, DENIED, CONTRADICTED }

    /**
     * {@code ANSWER_LIMITED}: havia unidade pertinente e aplicável, mas o percurso governado não produziu resposta
     * verificada (resposta-limite de selecção, composição ou verificação).
     */
    public enum Outcome { ANSWER, ANSWER_LIMITED, FACTS_INSUFFICIENT, NOT_APPLICABLE, KNOWLEDGE_INSUFFICIENT }

    public record FactView(ApplicabilityMarker marker, String label, FactState state, int turn, String evidence) {}

    public record PendingQuestion(ApplicabilityMarker marker, UUID unitId, String unitTitle, String text) {}

    public record UnitDecision(UUID unitId, String title, double similarity, String decision,
            List<String> missingFacts) {}

    public record Turn(int number, OffsetDateTime at, String message, String effectiveQuestion, boolean followUp,
            Outcome outcome, String reply, PendingQuestion complementaryQuestion, List<FactView> factsAfter,
            List<UnitDecision> units, Object answer) {}

    public record ConversationView(UUID id, OffsetDateTime startedAt, String anchorQuestion, List<FactView> facts,
            PendingQuestion pending, List<Turn> turns) {}

    /** Percurso de resposta existente, corrido com os factos da conversa visíveis ao filtro de âmbito. */
    public interface AnswerPipeline extends BiFunction<String, List<RetrievedCase>, AnswerResult> {}

    public record AnswerResult(String reply, boolean limit, Object payload) {}

    /**
     * Percurso de resposta com o contexto da conversa: a pergunta efectiva (âncora e seguimento), as unidades
     * recuperadas e as mensagens do utilizador no tema actual (a última é a da vez), para a resposta orientada.
     */
    public interface ConversationalPipeline {
        AnswerResult answer(String effective, List<RetrievedCase> retrieved, List<ConversationFocus.UserMessage> topic,
                Map<String, ConversationFocus.Remembered> topicMemory);
    }

    private static final class Conversation {
        final UUID id = UUID.randomUUID();
        final UUID organizationId;
        final OffsetDateTime startedAt = OffsetDateTime.now(ZoneOffset.UTC);
        volatile OffsetDateTime touchedAt = startedAt;
        /** Expirada e retirada: nenhuma vez em curso ou futura a pode usar (alterado só sob o monitor da conversa). */
        boolean closed;
        String anchor;
        final Map<ApplicabilityMarker, FactView> facts = new EnumMap<>(ApplicabilityMarker.class);
        PendingQuestion pending;
        final List<Turn> turns = new ArrayList<>();
        /** Mensagens do utilizador desde a pergunta de referência (tema actual). */
        final List<ConversationFocus.UserMessage> topicMessages = new ArrayList<>();
        /** Unidades pertinentes já encontradas no tema actual: a continuidade não depende do tamanho da mensagem. */
        final Set<UUID> topicUnits = new java.util.LinkedHashSet<>();
        /** O que o utilizador já disse sobre cada condição do texto validado, no tema actual. */
        final Map<String, ConversationFocus.Remembered> topicMemory = new java.util.HashMap<>();

        Conversation(UUID organizationId) {
            this.organizationId = organizationId;
        }
    }

    private static final Pattern YES = Pattern.compile("^(sim|s|correcto|certo|exacto|afirmativo|confirmo)\\b.*");
    private static final Pattern NO = Pattern.compile("^(nao|n|negativo|de modo nenhum|nada disso)\\b.*");

    private final Map<UUID, Conversation> conversations = new ConcurrentHashMap<>();
    private final RagSearchService rag;
    private final FiscalScopeFilter scopeFilter;
    private final FiscalScopeClassifier classifier;
    private final ApplicabilityMarkerDetector detector;
    private final double relevanceFloor;

    public ConversationService(RagSearchService rag, FiscalScopeFilter scopeFilter, FiscalScopeClassifier classifier,
            ApplicabilityMarkerDetector detector, GroundingProperties grounding, CompositionProperties composition) {
        this.rag = rag;
        this.scopeFilter = scopeFilter;
        this.classifier = classifier;
        this.detector = detector;
        this.relevanceFloor = composition != null && composition.governed() && composition.minimumScore() != null
                ? composition.minimumScore() : grounding.minimumRelevanceScore();
    }

    public ConversationView start(UUID organizationId) {
        evict();
        Conversation c = new Conversation(organizationId);
        conversations.put(c.id, c);
        return view(c);
    }

    public Optional<ConversationView> get(UUID organizationId, UUID id) {
        return find(organizationId, id).map(this::view);
    }

    private Optional<Conversation> find(UUID organizationId, UUID id) {
        Conversation c = conversations.get(id);
        if (c == null || !c.organizationId.equals(organizationId)) {
            return Optional.empty();
        }
        synchronized (c) {
            if (closeIfExpired(c)) {
                return Optional.empty();
            }
        }
        return Optional.of(c);
    }

    public Optional<Turn> turn(UUID organizationId, UUID id, String message, AnswerPipeline pipeline) {
        return turn(organizationId, id, message, (ConversationalPipeline) (e, r, t, m) -> pipeline.apply(e, r));
    }

    public Optional<Turn> turn(UUID organizationId, UUID id, String message, ConversationalPipeline pipeline) {
        Optional<Conversation> found = find(organizationId, id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Conversation c = found.get();
        synchronized (c) {
            // Revalida sob o monitor: a conversa pode ter expirado entre a procura e aqui.
            if (closeIfExpired(c)) {
                return Optional.empty();
            }
            c.touchedAt = OffsetDateTime.now(ZoneOffset.UTC);
            int number = c.turns.size() + 1;
            String norm = normalize(message);

            // 1. Resposta a uma pergunta complementar pendente?
            boolean answeredPending = false;
            if (c.pending != null && (YES.matcher(norm).matches() || NO.matcher(norm).matches())) {
                boolean yes = YES.matcher(norm).matches();
                record(c, c.pending.marker(), yes ? FactState.ESTABLISHED : FactState.DENIED, number, message, true);
                answeredPending = true;
            }

            // 2. Factos declarados ou negados na própria mensagem (vocabulário validado, detecção determinística).
            FiscalScope messageScope = classifier.classify(message);
            Set<ApplicabilityMarker> present = detector.detect(message, messageScope);
            Set<ApplicabilityMarker> affirmed = detector.detectAffirmed(message, messageScope);
            for (ApplicabilityMarker m : affirmed) {
                if (!(answeredPending && m == c.pending.marker())) {
                    record(c, m, FactState.DECLARED, number, message, false);
                }
            }
            for (ApplicabilityMarker m : present) {
                if (!affirmed.contains(m) && m.requirable()) {
                    record(c, m, FactState.DENIED, number, message, false);
                }
            }

            // 3. Continuidade: pergunta de referência e pergunta efectiva.
            boolean followUp;
            String effective;
            if (answeredPending || (c.anchor != null && isFollowUp(c, norm, message, messageScope))) {
                followUp = true;
                effective = answeredPending ? c.anchor : c.anchor + " " + message;
            } else {
                followUp = false;
                if (c.anchor != null) {
                    // Pergunta nova e independente: os factos do caso anterior não valem para ela. Ficam no histórico
                    // das vezes anteriores; voltam a contar só se forem declarados ou confirmados para este caso.
                    Map<ApplicabilityMarker, FactView> declaredNow = new EnumMap<>(ApplicabilityMarker.class);
                    for (ApplicabilityMarker m : affirmed) {
                        declaredNow.put(m, new FactView(m, m.label(), FactState.DECLARED, number, message));
                    }
                    for (ApplicabilityMarker m : present) {
                        if (!affirmed.contains(m) && m.requirable()) {
                            declaredNow.put(m, new FactView(m, m.label(), FactState.DENIED, number, message));
                        }
                    }
                    c.facts.clear();
                    c.facts.putAll(declaredNow);
                }
                c.anchor = message;
                effective = message;
                c.topicMessages.clear();
                c.topicUnits.clear();
                c.topicMemory.clear();
            }
            c.pending = null;
            c.topicMessages.add(new ConversationFocus.UserMessage(number, message));

            ConversationFacts facts = factsOf(c);
            Turn t = facts.apply(() -> decide(c, number, message, effective, followUp, facts, pipeline));
            c.turns.add(t);
            log.info("M1 conversa {} vez {}: {} (factos {})", c.id, number, t.outcome(), facts);
            return Optional.of(t);
        }
    }

    private Turn decide(Conversation c, int number, String message, String effective, boolean followUp,
            ConversationFacts facts, ConversationalPipeline pipeline) {
        // Num seguimento, a pergunta de referência é sempre recuperada também: o conhecimento já encontrado no tema
        // não se perde porque a mensagem nova, junta à âncora, se afasta dele.
        List<RetrievedCase> retrieved = followUp && !effective.equals(c.anchor)
                ? merge(rag.findSimilar(c.organizationId, c.anchor), rag.findSimilar(c.organizationId, effective))
                : rag.findSimilar(c.organizationId, effective);
        List<RetrievedCase> relevant = retrieved.stream()
                .filter(r -> Double.isFinite(r.similarity()) && r.similarity() >= relevanceFloor).toList();
        FiscalScopeFilter.FilterOutcome scope = scopeFilter.filterDetailed(effective, relevant);
        List<UnitDecision> units = new ArrayList<>();
        for (RetrievedCase r : relevant) {
            if (r.sourceQaId() == null) {
                continue;
            }
            Set<ApplicabilityMarker> missing = scope.missingRequiredByQa().getOrDefault(r.sourceQaId(), Set.of());
            ScopeReason reason = scope.reasonByQa().get(r.sourceQaId());
            units.add(new UnitDecision(r.sourceQaId(), r.title(), r.similarity(),
                    reason == null ? "—" : reason.name(), missing.stream().map(ApplicabilityMarker::label).toList()));
            c.topicUnits.add(r.sourceQaId());
        }
        List<ConversationFocus.UserMessage> topic = List.copyOf(c.topicMessages);

        boolean anyKept = scope.kept().stream().anyMatch(k -> k.sourceQaId() != null);
        if (anyKept) {
            AnswerResult a = pipeline.answer(effective, retrieved, topic, c.topicMemory);
            return new Turn(number, now(), message, effective, followUp,
                    a.limit() ? Outcome.ANSWER_LIMITED : Outcome.ANSWER, a.reply(), null,
                    factViews(c), units, a.payload());
        }

        // Unidade pertinente cujo único impedimento é um facto exigido ainda não esclarecido.
        for (RetrievedCase r : relevant) {
            if (r.sourceQaId() == null
                    || scope.reasonByQa().get(r.sourceQaId()) != ScopeReason.APPLICABILITY_CONTEXT_MISSING) {
                continue;
            }
            Set<ApplicabilityMarker> missing = scope.missingRequiredByQa().getOrDefault(r.sourceQaId(), Set.of());
            Optional<ApplicabilityMarker> denied = missing.stream().filter(facts.negated()::contains).findFirst();
            if (denied.isPresent()) {
                String reply = "O conhecimento validado «" + r.title() + "» não se aplica: exige «"
                        + denied.get().label() + "», e indicou que essa condição não se verifica.";
                return new Turn(number, now(), message, effective, followUp, Outcome.NOT_APPLICABLE, reply, null,
                        factViews(c), units, null);
            }
            Optional<ApplicabilityMarker> ask = missing.stream().findFirst();
            if (ask.isPresent()) {
                PendingQuestion q = new PendingQuestion(ask.get(), r.sourceQaId(), r.title(),
                        "Para saber se o conhecimento validado «" + r.title() + "» se aplica ao seu caso, preciso de"
                                + " confirmar um facto: a situação diz respeito a «" + ask.get().label()
                                + "»? (responda sim ou não)");
                c.pending = q;
                return new Turn(number, now(), message, effective, followUp, Outcome.FACTS_INSUFFICIENT, q.text(), q,
                        factViews(c), units, null);
            }
        }

        // Unidade pertinente excluída pelos factos.
        for (RetrievedCase r : relevant) {
            if (r.sourceQaId() != null
                    && scope.reasonByQa().get(r.sourceQaId()) == ScopeReason.APPLICABILITY_EXCLUDED) {
                String reply = "O conhecimento validado «" + r.title() + "» foi encontrado, mas não se aplica: a regra"
                        + " de aplicabilidade validada exclui a situação indicada.";
                return new Turn(number, now(), message, effective, followUp, Outcome.NOT_APPLICABLE, reply, null,
                        factViews(c), units, null);
            }
        }

        // Sem unidade pertinente aplicável nem facto a esclarecer: o percurso governado devolve a resposta-limite.
        AnswerResult limit = pipeline.answer(effective, retrieved, topic, c.topicMemory);
        return new Turn(number, now(), message, effective, followUp, Outcome.KNOWLEDGE_INSUFFICIENT, limit.reply(),
                null, factViews(c), units, limit.payload());
    }

    /** Começo elíptico de seguimento: «e …», «e se …», «e no caso …», «e quanto …», «mas …», «então …». */
    private static final Pattern FOLLOW_UP_START = Pattern.compile("^(e|e se|e no caso|e quanto|e para|e quando|mas|entao)\\b.*");

    /**
     * Continua o tema, salvo mudança explícita: uma indicação de outro caso («outro caso», «outra pessoa», «outra
     * questão»…) abre sempre tema novo. Uma mensagem com começo elíptico curto continua sempre (mesmo que
     * mude de imposto: «E no caso do IRC?»). Fora disso decide, por esta ordem: (1) se a própria mensagem recupera
     * conhecimento pertinente já encontrado no tema, continua (nomear outro imposto como despesa — «Paguei … o IMI»
     * — não muda o caso); (2) se indica um imposto ou uma operação fiscal próprios diferentes dos da pergunta de
     * referência, abre tema novo; (3) se recupera só conhecimento pertinente que o tema não tinha, abre tema novo;
     * (4) caso contrário continua. O tamanho da mensagem não decide: uma mensagem longa com factos novos
     * («A sociedade não exerceu …») ou uma pergunta sobre o que falta saber continua o caso.
     */
    /** Indicação explícita de outro caso: abre sempre tema novo, com factos e memória limpos. */
    private static final Pattern NEW_CASE = Pattern.compile("(^|\\b)(outro caso|noutro caso|num outro caso|caso diferente"
            + "|outra situacao|situacao diferente|outra questao|outra pergunta|nova pergunta|outro assunto"
            + "|mudando de assunto|mudar de assunto|outra pessoa|outro contribuinte|outra empresa|outra sociedade)\\b");

    private boolean isFollowUp(Conversation c, String norm, String message, FiscalScope messageScope) {
        if (NEW_CASE.matcher(norm).find()) {
            return false;
        }
        int words = norm.isBlank() ? 0 : norm.split("\\s+").length;
        if (words <= 12 && FOLLOW_UP_START.matcher(norm).matches()) {
            return true;
        }
        Set<UUID> own = new java.util.HashSet<>();
        for (RetrievedCase r : rag.findSimilar(c.organizationId, message)) {
            if (r.sourceQaId() != null && Double.isFinite(r.similarity()) && r.similarity() >= relevanceFloor) {
                own.add(r.sourceQaId());
            }
        }
        if (own.stream().anyMatch(c.topicUnits::contains)) {
            return true;
        }
        FiscalScope anchorScope = classifier.classify(c.anchor);
        boolean ownDifferentDomain = !anchorScope.domains().isEmpty() && !messageScope.domains().isEmpty()
                && messageScope.domains().stream().noneMatch(anchorScope.domains()::contains);
        boolean ownDifferentOperation = !messageScope.operations().isEmpty()
                && messageScope.operations().stream().noneMatch(anchorScope.operations()::contains);
        if (ownDifferentDomain || ownDifferentOperation) {
            return false;
        }
        return own.isEmpty();
    }

    /** União das duas recuperações, sem repetir unidades (fica a maior semelhança), por semelhança decrescente. */
    static List<RetrievedCase> merge(List<RetrievedCase> a, List<RetrievedCase> b) {
        Map<Object, RetrievedCase> byKey = new java.util.LinkedHashMap<>();
        for (RetrievedCase r : concat(a, b)) {
            Object key = r.sourceQaId() != null ? r.sourceQaId()
                    : java.util.Arrays.asList(r.sourceKind(), r.title(), r.content());
            RetrievedCase prev = byKey.get(key);
            if (prev == null || (Double.isFinite(r.similarity()) && r.similarity() > prev.similarity())) {
                byKey.put(key, r);
            }
        }
        List<RetrievedCase> out = new ArrayList<>(byKey.values());
        out.sort(java.util.Comparator.comparingDouble((RetrievedCase r) ->
                Double.isFinite(r.similarity()) ? r.similarity() : Double.NEGATIVE_INFINITY).reversed());
        return out;
    }

    private static List<RetrievedCase> concat(List<RetrievedCase> a, List<RetrievedCase> b) {
        List<RetrievedCase> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    /**
     * Regista um facto. Uma resposta explícita a uma pergunta complementar ({@code fromAnswer}) fixa o estado
     * (estabelecido ou negado) e resolve uma contradição anterior. Fora disso, afirmar o que antes se negou — ou negar o
     * que antes se afirmou — torna o facto contraditado: deixa de contar e volta a ser perguntado.
     */
    private void record(Conversation c, ApplicabilityMarker m, FactState state, int turn, String evidence,
            boolean fromAnswer) {
        FactView prev = c.facts.get(m);
        FactState next = state;
        if (!fromAnswer && prev != null) {
            boolean prevPositive = prev.state() == FactState.DECLARED || prev.state() == FactState.ESTABLISHED;
            boolean prevNegative = prev.state() == FactState.DENIED;
            boolean nowPositive = state == FactState.DECLARED;
            if ((prevPositive && !nowPositive) || (prevNegative && nowPositive)
                    || prev.state() == FactState.CONTRADICTED) {
                next = FactState.CONTRADICTED;
            } else if (prev.state() == FactState.ESTABLISHED) {
                next = FactState.ESTABLISHED; // repetir o que já foi confirmado não o rebaixa
            }
        }
        c.facts.put(m, new FactView(m, m.label(), next, turn, evidence));
    }

    private static ConversationFacts factsOf(Conversation c) {
        Set<ApplicabilityMarker> yes = EnumSet.noneOf(ApplicabilityMarker.class);
        Set<ApplicabilityMarker> no = EnumSet.noneOf(ApplicabilityMarker.class);
        Set<ApplicabilityMarker> unresolved = EnumSet.noneOf(ApplicabilityMarker.class);
        for (FactView f : c.facts.values()) {
            switch (f.state()) {
                case DECLARED, ESTABLISHED -> yes.add(f.marker());
                case DENIED -> no.add(f.marker());
                case CONTRADICTED -> unresolved.add(f.marker()); // nunca afirmado pelo texto: volta a ser perguntado
            }
        }
        return new ConversationFacts(yes, no, unresolved);
    }

    private static List<FactView> factViews(Conversation c) {
        return List.copyOf(c.facts.values());
    }

    private ConversationView view(Conversation c) {
        synchronized (c) {
            return new ConversationView(c.id, c.startedAt, c.anchor, factViews(c), c.pending, List.copyOf(c.turns));
        }
    }

    /** Sob o monitor da conversa: fecha e retira se expirou (ou já estava fechada). */
    private boolean closeIfExpired(Conversation c) {
        if (!c.closed && c.touchedAt.isBefore(OffsetDateTime.now(ZoneOffset.UTC).minus(TTL))) {
            c.closed = true;
        }
        if (c.closed) {
            conversations.remove(c.id, c);
        }
        return c.closed;
    }

    private void evict() {
        for (Conversation c : List.copyOf(conversations.values())) {
            synchronized (c) {
                closeIfExpired(c);
            }
        }
        if (conversations.size() >= MAX_CONVERSATIONS) {
            conversations.values().stream().min(java.util.Comparator.comparing(c -> c.touchedAt))
                    .ifPresent(c -> {
                        synchronized (c) {
                            c.closed = true;
                            conversations.remove(c.id, c);
                        }
                    });
        }
    }

    /** Testes: faz a conversa parecer inactiva há mais do que o prazo de expiração. */
    void ageForTest(UUID id, Duration by) {
        Conversation c = conversations.get(id);
        synchronized (c) {
            c.touchedAt = c.touchedAt.minus(by);
        }
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    static String normalize(String s) {
        String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return n.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
    }
}
