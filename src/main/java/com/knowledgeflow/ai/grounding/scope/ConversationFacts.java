package com.knowledgeflow.ai.grounding.scope;

import com.knowledgeflow.knowledge.enums.ApplicabilityMarker;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * M1 — factos esclarecidos numa conversa, expressos só no vocabulário validado de aplicabilidade
 * ({@link ApplicabilityMarker}). Não introduz condições novas: só diz que um marcador já declarado pelas regras das Q&amp;A
 * foi afirmado ou negado pelo utilizador.
 * <p>
 * O filtro de âmbito junta-os aos marcadores detectados na pergunta da vez: um facto afirmado conta como afirmado (para o
 * contexto obrigatório) e como presente (para as exclusões); um facto negado deixa de contar, mesmo que a pergunta o
 * mencione. Um facto contraditado ({@code unresolved}) nunca conta como afirmado — mesmo que o texto da pergunta o
 * volte a mostrar — até ser esclarecido; para as exclusões continua presente (na dúvida exclui).
 */
public record ConversationFacts(Set<ApplicabilityMarker> affirmed, Set<ApplicabilityMarker> negated,
        Set<ApplicabilityMarker> unresolved) {

    private static final ThreadLocal<ConversationFacts> CURRENT = new ThreadLocal<>();

    public ConversationFacts {
        affirmed = affirmed == null || affirmed.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(affirmed));
        negated = negated == null || negated.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(negated));
        unresolved = unresolved == null || unresolved.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(unresolved));
    }

    public ConversationFacts(Set<ApplicabilityMarker> affirmed, Set<ApplicabilityMarker> negated) {
        this(affirmed, negated, Set.of());
    }

    public static ConversationFacts none() {
        return new ConversationFacts(Set.of(), Set.of(), Set.of());
    }

    /** Factos da conversa em curso nesta thread (nenhum fora de uma conversa). */
    public static ConversationFacts current() {
        ConversationFacts f = CURRENT.get();
        return f == null ? none() : f;
    }

    /** Corre {@code work} com estes factos visíveis ao filtro de âmbito; repõe sempre o estado anterior. */
    public <T> T apply(Supplier<T> work) {
        ConversationFacts previous = CURRENT.get();
        CURRENT.set(this);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** Marcadores presentes, para as exclusões: detectados + afirmados − negados (os contraditados ficam). */
    Set<ApplicabilityMarker> mergePresent(Set<ApplicabilityMarker> detected) {
        EnumSet<ApplicabilityMarker> s = EnumSet.noneOf(ApplicabilityMarker.class);
        s.addAll(detected);
        s.addAll(affirmed);
        s.removeAll(negated);
        return s;
    }

    /** Marcadores afirmados, para o contexto obrigatório: detectados + afirmados − negados − contraditados. */
    Set<ApplicabilityMarker> mergeAffirmed(Set<ApplicabilityMarker> detected) {
        Set<ApplicabilityMarker> s = mergePresent(detected);
        s.removeAll(unresolved);
        return s;
    }
}
