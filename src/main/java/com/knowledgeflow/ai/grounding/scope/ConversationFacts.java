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
 * mencione.
 */
public record ConversationFacts(Set<ApplicabilityMarker> affirmed, Set<ApplicabilityMarker> negated) {

    private static final ThreadLocal<ConversationFacts> CURRENT = new ThreadLocal<>();

    public ConversationFacts {
        affirmed = affirmed == null || affirmed.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(affirmed));
        negated = negated == null || negated.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(negated));
    }

    public static ConversationFacts none() {
        return new ConversationFacts(Set.of(), Set.of());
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

    Set<ApplicabilityMarker> mergePresent(Set<ApplicabilityMarker> detected) {
        EnumSet<ApplicabilityMarker> s = EnumSet.noneOf(ApplicabilityMarker.class);
        s.addAll(detected);
        s.addAll(affirmed);
        s.removeAll(negated);
        return s;
    }
}
