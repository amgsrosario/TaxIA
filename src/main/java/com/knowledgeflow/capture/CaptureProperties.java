package com.knowledgeflow.capture;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * KF-CAP-01 — captação de conhecimento ({@code knowledgeflow.capture}). Reutiliza a recolha das FAQ
 * ({@code knowledgeflow.ingestion.at-faq}) e a importação de Q&A; aqui só se configuram o rótulo da fonte, a origem
 * das importações e o agendamento.
 *
 * @param sourceMode       rótulo obrigatório da fonte configurada: {@code SIMULADO} ou {@code REAL}
 * @param importSources    origens ({@code sourceSystem}) das importações em massa a apresentar
 * @param schedule         recolha periódica (desligada por omissão)
 * @param simulatedSource  controlo da fonte simulada local (só ensaio)
 * @param realOrganizationId com {@code sourceMode=REAL}: única organização em que a recolha pode correr (isola o
 *                         adquirido real do conjunto fictício e do conhecimento validado de outras organizações)
 */
@ConfigurationProperties(prefix = "knowledgeflow.capture")
public record CaptureProperties(SourceMode sourceMode, List<String> importSources, Schedule schedule,
        SimulatedSource simulatedSource, UUID realOrganizationId) {

    public CaptureProperties(SourceMode sourceMode, List<String> importSources, Schedule schedule,
            SimulatedSource simulatedSource) {
        this(sourceMode, importSources, schedule, simulatedSource, null);
    }

    public enum SourceMode { SIMULADO, REAL }

    /**
     * @param enabled        liga o agendamento (omissão: desligado)
     * @param interval       intervalo entre o fim de uma execução e o início da seguinte
     * @param initialDelay   espera até à primeira execução
     * @param maxPages       limite de páginas por execução (só aperta o limite da recolha)
     * @param maxItems       limite de FAQ por execução (só aperta o limite da recolha)
     * @param maxRuns        número máximo de execuções agendadas desde o arranque (0 = sem limite)
     * @param organizationId organização em nome da qual corre
     * @param actingUserId   utilizador registado na auditoria das execuções agendadas
     */
    public record Schedule(boolean enabled, Duration interval, Duration initialDelay, Integer maxPages,
            Integer maxItems, int maxRuns, UUID organizationId, UUID actingUserId) {}

    /** @param controlUrl endereço local de controlo da fonte simulada (vazio = sem controlo) */
    public record SimulatedSource(String controlUrl) {}

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public CaptureProperties {
        sourceMode = sourceMode == null ? SourceMode.SIMULADO : sourceMode;
        importSources = importSources == null || importSources.isEmpty() ? List.of("kf-cap-01-importacao")
                : List.copyOf(importSources);
        schedule = schedule == null ? new Schedule(false, Duration.ofHours(6), Duration.ofMinutes(1), null, null, 0,
                null, null) : schedule;
        simulatedSource = simulatedSource == null ? new SimulatedSource(null) : simulatedSource;
    }
}
