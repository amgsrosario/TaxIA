package com.knowledgeflow.capture;

import com.knowledgeflow.ingestion.atfaq.AtFaqImportService;
import com.knowledgeflow.ingestion.atfaq.AtFaqImportService.AtFaqRunResult;
import com.knowledgeflow.ingestion.atfaq.AtFaqIngestionRunRepository;
import com.knowledgeflow.ingestion.atfaq.AtFaqProperties;
import com.knowledgeflow.ingestion.atfaq.AtFaqRunStatus;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.stereotype.Component;

/**
 * Uma única recolha de cada vez: as execuções manuais e agendadas passam por aqui. Recusa se outra estiver em curso
 * neste processo (bloqueio) ou registada como em curso na base por outra instância. Uma execução interrompida (processo
 * terminado) fica registada como em curso; deixa de bloquear depois do tempo máximo de uma execução mais 5 minutos, e a
 * recolha seguinte retoma a partir do estado já registado (a deduplicação por impressão digital evita repetições).
 */
@Component
public class CaptureRunGate {

    private final AtFaqImportService importService;
    private final AtFaqIngestionRunRepository runRepository;
    private final java.time.Duration staleAfter;
    private final ReentrantLock lock = new ReentrantLock();

    public CaptureRunGate(AtFaqImportService importService, AtFaqIngestionRunRepository runRepository,
            AtFaqProperties atFaq) {
        this.importService = importService;
        this.runRepository = runRepository;
        this.staleAfter = atFaq.getMaxRunDuration().plusMinutes(5);
    }

    /** Recolha incremental (importação para o circuito comum), ou vazio se já houver uma em curso. */
    public Optional<AtFaqRunResult> collect(UUID organizationId, UUID actingUserId, Integer maxPages,
            Integer maxItems) {
        if (!lock.tryLock()) {
            return Optional.empty();
        }
        try {
            if (runRepository.existsByOrganizationIdAndStatusAndStartedAtAfter(organizationId, AtFaqRunStatus.RUNNING,
                    java.time.OffsetDateTime.now().minus(staleAfter))) {
                return Optional.empty();
            }
            return Optional.of(importService.importRun(organizationId, actingUserId, maxPages, maxItems));
        } finally {
            lock.unlock();
        }
    }

    public boolean running() {
        return lock.isLocked();
    }
}
