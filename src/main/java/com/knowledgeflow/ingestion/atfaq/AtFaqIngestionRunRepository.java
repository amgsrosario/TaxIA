package com.knowledgeflow.ingestion.atfaq;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AtFaqIngestionRunRepository extends JpaRepository<AtFaqIngestionRun, UUID> {

    Optional<AtFaqIngestionRun> findByIdAndOrganizationId(UUID id, UUID organizationId);

    /** KF-CAP-01: execuções mais recentes. */
    java.util.List<AtFaqIngestionRun> findTop20ByOrganizationIdOrderByStartedAtDesc(UUID organizationId);

    /** KF-CAP-01: há uma execução em curso nesta organização (prevenção de execuções sobrepostas). */
    boolean existsByOrganizationIdAndStatusAndStartedAtAfter(UUID organizationId, AtFaqRunStatus status,
            java.time.OffsetDateTime startedAfter);
}
