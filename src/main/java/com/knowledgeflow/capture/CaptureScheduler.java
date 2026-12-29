package com.knowledgeflow.capture;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/**
 * Recolha periódica e incremental (KF-CAP-01). Desligada por omissão. Com {@code enabled=true}: intervalo fixo entre o
 * fim de uma execução e o início da seguinte; limites de páginas, itens e número de execuções; nunca sobreposta (via
 * {@link CaptureRunGate}); suspensível e retomável sem reiniciar.
 */
@Component
public class CaptureScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(CaptureScheduler.class);

    public record Status(boolean enabled, boolean suspended, boolean running, String interval, int maxRuns,
            int runsDone, int skippedOverlap, OffsetDateTime lastStart, String lastOutcome) {}

    private final CaptureProperties.Schedule cfg;
    private final CaptureRunGate gate;
    private final AtomicBoolean suspended = new AtomicBoolean(false);
    private final AtomicInteger runs = new AtomicInteger();
    private final AtomicInteger skipped = new AtomicInteger();
    private final AtomicReference<OffsetDateTime> lastStart = new AtomicReference<>();
    private final AtomicReference<String> lastOutcome = new AtomicReference<>("—");
    private ThreadPoolTaskScheduler scheduler;
    private ScheduledFuture<?> future;
    private volatile boolean started;

    public CaptureScheduler(CaptureProperties properties, CaptureRunGate gate) {
        this.cfg = properties.schedule();
        this.gate = gate;
        if (cfg.enabled() && (cfg.organizationId() == null || cfg.actingUserId() == null || cfg.interval() == null
                || cfg.interval().isNegative() || cfg.interval().isZero())) {
            throw new IllegalStateException("knowledgeflow.capture.schedule: com enabled=true são obrigatórios"
                    + " organization-id, acting-user-id e um interval positivo");
        }
    }

    @Override
    public void start() {
        started = true;
        if (!cfg.enabled()) {
            log.info("KF-CAP-01: recolha periódica desligada (knowledgeflow.capture.schedule.enabled=false)");
            return;
        }
        scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("kf-cap-01-");
        scheduler.initialize();
        Instant first = Instant.now().plus(cfg.initialDelay() == null ? java.time.Duration.ZERO : cfg.initialDelay());
        future = scheduler.scheduleWithFixedDelay(this::tick, first, cfg.interval());
        log.info("KF-CAP-01: recolha periódica ligada — intervalo {}, máximo de execuções {}", cfg.interval(),
                cfg.maxRuns());
    }

    void tick() {
        if (suspended.get()) {
            return;
        }
        if (cfg.maxRuns() > 0 && runs.get() >= cfg.maxRuns()) {
            lastOutcome.set("limite de execuções atingido (" + cfg.maxRuns() + ")");
            return;
        }
        lastStart.set(OffsetDateTime.now(ZoneOffset.UTC));
        try {
            var result = gate.collect(cfg.organizationId(), cfg.actingUserId(), cfg.maxPages(), cfg.maxItems());
            if (result.isEmpty()) {
                skipped.incrementAndGet();
                lastOutcome.set("não executada: outra recolha em curso");
            } else {
                runs.incrementAndGet();
                lastOutcome.set(result.get().status() + " (execução " + result.get().runId() + ")");
            }
        } catch (RuntimeException e) {
            runs.incrementAndGet();
            lastOutcome.set("falha: " + e.getClass().getSimpleName() + " — " + e.getMessage());
            log.warn("KF-CAP-01: recolha agendada falhou; a próxima execução retoma a partir do estado registado", e);
        }
    }

    public void suspend() {
        suspended.set(true);
    }

    public void resume() {
        suspended.set(false);
    }

    public Status status() {
        return new Status(cfg.enabled(), suspended.get(), gate.running(), String.valueOf(cfg.interval()),
                cfg.maxRuns(), runs.get(), skipped.get(), lastStart.get(), lastOutcome.get());
    }

    @Override
    public void stop() {
        if (future != null) {
            future.cancel(false);
        }
        if (scheduler != null) {
            scheduler.shutdown();
        }
        started = false;
    }

    @Override
    public boolean isRunning() {
        return started;
    }
}
