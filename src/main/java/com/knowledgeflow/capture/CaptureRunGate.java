package com.knowledgeflow.capture;

import com.knowledgeflow.ingestion.atfaq.AtFaqImportService;
import com.knowledgeflow.ingestion.atfaq.AtFaqImportService.AtFaqRunResult;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Uma única recolha de cada vez por organização, em todos os percursos que a executam (KF-CAP-01, agendamento e o
 * endpoint de ingestão das FAQ) e em todas as instâncias ligadas à mesma base.
 * <p>
 * Exclusão atómica: bloqueio consultivo de sessão do PostgreSQL ({@code pg_try_advisory_lock}), detido numa ligação
 * própria durante toda a execução. Se o processo terminar a meio, a sessão fecha e o bloqueio liberta-se sozinho; a
 * recolha seguinte retoma a partir do estado registado (a deduplicação por impressão digital evita repetições). Noutras
 * bases (H2 dos testes unitários) fica só o bloqueio do processo.
 */
@Component
public class CaptureRunGate {

    private static final Logger log = LoggerFactory.getLogger(CaptureRunGate.class);
    /** Espaço de chaves próprio da captação (constante arbitrária). */
    static final long KEY_SPACE = 0x4B46434150303100L; // "KFCAP01\0"

    private final AtFaqImportService importService;
    private final DataSource dataSource;
    private final CaptureProperties properties;
    /** Bloqueio do processo por organização (a exclusão PostgreSQL também é por organização). */
    private final java.util.concurrent.ConcurrentHashMap<UUID, ReentrantLock> locals =
            new java.util.concurrent.ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public CaptureRunGate(AtFaqImportService importService, DataSource dataSource, CaptureProperties properties) {
        this.importService = importService;
        this.dataSource = dataSource;
        this.properties = properties;
        if (properties != null && properties.sourceMode() == CaptureProperties.SourceMode.REAL
                && properties.realOrganizationId() == null) {
            throw new IllegalStateException("knowledgeflow.capture: com source-mode=REAL é obrigatório"
                    + " real-organization-id (organização dedicada à recolha real)");
        }
    }

    /** Testes: sem propriedades (fonte simulada). */
    public CaptureRunGate(AtFaqImportService importService, DataSource dataSource) {
        this(importService, dataSource, null);
    }

    /** Recolha incremental (importação para o circuito comum), ou vazio se já houver uma em curso. */
    public Optional<AtFaqRunResult> collect(UUID organizationId, UUID actingUserId, Integer maxPages,
            Integer maxItems) {
        return exclusive(organizationId, () -> importService.importRun(organizationId, actingUserId, maxPages, maxItems));
    }

    /** Corre {@code work} em exclusão com qualquer outra recolha da organização; vazio se não obtiver a exclusão. */
    public <T> Optional<T> exclusive(UUID organizationId, Supplier<T> work) {
        if (properties != null && properties.sourceMode() == CaptureProperties.SourceMode.REAL
                && !organizationId.equals(properties.realOrganizationId())) {
            throw new com.knowledgeflow.common.error.BusinessException(
                    com.knowledgeflow.common.error.ApiErrorCode.FORBIDDEN,
                    "A recolha da fonte real só corre na organização dedicada à recolha real");
        }
        ReentrantLock local = locals.computeIfAbsent(organizationId, k -> new ReentrantLock());
        if (!local.tryLock()) {
            return Optional.empty();
        }
        try (Connection con = dataSource.getConnection()) {
            boolean postgres = con.getMetaData().getDatabaseProductName().toLowerCase().contains("postgres");
            long key = key(organizationId);
            if (postgres && !advisory(con, "SELECT pg_try_advisory_lock(?)", key)) {
                return Optional.empty();
            }
            try {
                return Optional.ofNullable(work.get());
            } finally {
                if (postgres && !advisory(con, "SELECT pg_advisory_unlock(?)", key)) {
                    log.warn("KF-CAP-01: bloqueio consultivo já não estava detido ao terminar a recolha");
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("KF-CAP-01: exclusão da recolha indisponível", e);
        } finally {
            local.unlock();
        }
    }

    /** Chave do bloqueio consultivo da organização (pública para os testes de exclusão entre sessões). */
    public static long key(UUID organizationId) {
        return KEY_SPACE ^ organizationId.getMostSignificantBits() ^ organizationId.getLeastSignificantBits();
    }

    private static boolean advisory(Connection con, String sql, long key) throws SQLException {
        try (PreparedStatement ps = con.prepareStatement(sql)) {
            ps.setLong(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    public boolean running() {
        return locals.values().stream().anyMatch(ReentrantLock::isLocked);
    }
}
