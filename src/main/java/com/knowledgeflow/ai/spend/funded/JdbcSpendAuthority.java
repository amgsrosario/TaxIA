package com.knowledgeflow.ai.spend.funded;

import com.knowledgeflow.ai.spend.SpendRefusedException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link SpendAuthority} sobre a base financeira dedicada ({@code finance/kf-demo-01-finance.sql}). A aplicação só
 * executa as funções {@code fin.*}; a identidade da base e do envelope é verificada na mesma transacção de cada
 * operação. Erro de base, de credencial ou de identidade = {@link SpendRefusedException}.
 */
public class JdbcSpendAuthority implements SpendAuthority {

    private static final Logger log = LoggerFactory.getLogger(JdbcSpendAuthority.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Identity expected;

    public JdbcSpendAuthority(DataSource dataSource, Identity expected) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tx.setTimeout(30);
        this.expected = Objects.requireNonNull(expected);
    }

    @Override
    public Identity expectedIdentity() {
        return expected;
    }

    @Override
    public Reservation reserve(String provider, String model, int maxInputTokens, int maxOutputTokens,
            String purpose) {
        return inTx("reserva", () -> {
            Map<String, Object> r = jdbc.queryForMap(
                    "SELECT reservation_id, reserved_usd FROM fin.reserve(?, ?, ?, ?, ?, ?)",
                    expected.envelopeId(), provider, model, maxInputTokens, maxOutputTokens, purpose);
            return new Reservation((UUID) r.get("reservation_id"), provider, model, maxInputTokens, maxOutputTokens,
                    (BigDecimal) r.get("reserved_usd"), purpose);
        });
    }

    @Override
    public BigDecimal settle(Reservation r, long inputTokens, long outputTokens, String modelReported) {
        return inTx("liquidação", () -> jdbc.queryForObject("SELECT fin.settle(?, ?, ?, ?)", BigDecimal.class,
                r.id(), inputTokens, outputTokens, modelReported));
    }

    @Override
    public BigDecimal fail(Reservation r, String detail) {
        return inTx("falha", () -> jdbc.queryForObject("SELECT fin.fail(?, ?)", BigDecimal.class, r.id(), detail));
    }

    @Override
    public Status status() {
        return inTx("estado", () -> jdbc.queryForObject("SELECT * FROM fin.status(?)", (rs, n) -> new Status(
                rs.getBigDecimal("cap_usd"), rs.getBigDecimal("committed_usd"), rs.getBigDecimal("available_usd"),
                rs.getBigDecimal("settled_usd"), rs.getInt("unsettled_reservations"),
                rs.getBigDecimal("unsettled_usd"), rs.getBigDecimal("failed_usd"), rs.getInt("requests"),
                rs.getInt("max_requests"), rs.getString("tripped_reason")), expected.envelopeId()));
    }

    private void verifyIdentity() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT database, envelope_id, cap_usd FROM fin.identity()");
        boolean match = rows.stream().anyMatch(row -> expected.database().equals(row.get("database"))
                && expected.envelopeId().equals(row.get("envelope_id"))
                && row.get("cap_usd") instanceof BigDecimal cap && cap.compareTo(expected.capUsd()) == 0);
        if (!match) {
            throw new SpendRefusedException("Autoridade financeira não verificada: esperado " + expected
                    + ", encontrado " + rows);
        }
    }

    private <T> T inTx(String operation, Supplier<T> work) {
        try {
            return tx.execute(status -> {
                verifyIdentity();
                return work.get();
            });
        } catch (SpendRefusedException e) {
            throw e;
        } catch (DataAccessException | TransactionException e) {
            String reason = rootMessage(e);
            log.warn("Autoridade financeira recusou a {} ({}): {}", operation, expected.envelopeId(), reason);
            throw new SpendRefusedException("Autoridade financeira recusou a " + operation + ": " + reason);
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return m == null ? t.getClass().getSimpleName() : m.lines().findFirst().orElse(m);
    }
}
