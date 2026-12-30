package com.knowledgeflow.ai.transcript;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Rasto das decisões de autorização de um pedido (KF-DEMO-PARCEIRO I4): relevância e âmbito por
 * candidato e o número de afirmações examinadas pelo validador. Só existe enquanto o registo de
 * demonstração estiver ligado ({@link #begin()} no início do pedido, {@link #end()} no fim); com o
 * registo desligado todas as operações são nulas. O pipeline de pergunta é síncrono na thread do
 * pedido, por isso o rasto é por thread.
 */
public final class GroundingTrace {

    /** Decisão sobre um candidato recuperado. */
    public record CandidateDecision(UUID sourceQaId, String title, double similarity, String stage, String outcome) {}

    private static final ThreadLocal<GroundingTrace> CURRENT = new ThreadLocal<>();

    private final List<CandidateDecision> decisions = new ArrayList<>();
    private final Map<String, Object> facts = new LinkedHashMap<>();

    private GroundingTrace() {
    }

    public static void begin() {
        CURRENT.set(new GroundingTrace());
    }

    public static GroundingTrace end() {
        GroundingTrace trace = CURRENT.get();
        CURRENT.remove();
        return trace;
    }

    public static void decision(UUID sourceQaId, String title, double similarity, String stage, String outcome) {
        GroundingTrace trace = CURRENT.get();
        if (trace != null) {
            trace.decisions.add(new CandidateDecision(sourceQaId, title, similarity, stage, outcome));
        }
    }

    public static void fact(String key, Object value) {
        GroundingTrace trace = CURRENT.get();
        if (trace != null) {
            trace.facts.put(key, value);
        }
    }

    public List<CandidateDecision> decisions() {
        return List.copyOf(decisions);
    }

    public Map<String, Object> facts() {
        return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(facts));
    }
}
