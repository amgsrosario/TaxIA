package com.knowledgeflow.ai.spend.funded;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.knowledgeflow.ai.AIRequest;
import com.knowledgeflow.ai.AIResponse;
import com.knowledgeflow.ai.spend.SpendRefusedException;
import com.knowledgeflow.pgtest.PgContainers;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * L6 (KF-DEMO-01): eficácia do controlo financeiro sobre a base dedicada real (PostgreSQL), sem chamadas pagas. A
 * aplicação liga-se com o papel {@code kf_fin_app}; o envelope e os preços são escritos pelo dono.
 */
class SpendAuthorityIT {

    static final PostgreSQLContainer<?> pg = PgContainers.pgvector().withDatabaseName("kf_demo01_finance");
    static final String APP_PASSWORD = "it-only-" + java.util.UUID.randomUUID();
    static final String PROVIDER = "anthropic";
    static final String MODEL = "claude-haiku-4-5-20251001";

    static JdbcTemplate owner;
    static PGSimpleDataSource appDs;
    static int envelopeSeq;
    String envelope;

    @BeforeAll
    static void start() throws Exception {
        pg.start();
        try (Connection c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                Statement st = c.createStatement()) {
            st.execute("CREATE EXTENSION IF NOT EXISTS pgcrypto");
            st.execute("CREATE ROLE kf_fin_app LOGIN PASSWORD '" + APP_PASSWORD + "'");
            st.execute(Files.readString(Path.of("src/main/resources/finance/kf-demo-01-finance.sql"),
                    StandardCharsets.UTF_8));
        }
        PGSimpleDataSource ownerDs = new PGSimpleDataSource();
        ownerDs.setUrl(pg.getJdbcUrl());
        ownerDs.setUser(pg.getUsername());
        ownerDs.setPassword(pg.getPassword());
        owner = new JdbcTemplate(ownerDs);
        owner.update("INSERT INTO fin.price VALUES (?, ?, 1.000000, 5.000000, 'teste')", PROVIDER, MODEL);
        appDs = new PGSimpleDataSource();
        appDs.setUrl(pg.getJdbcUrl());
        appDs.setUser("kf_fin_app");
        appDs.setPassword(APP_PASSWORD);
    }

    @AfterAll
    static void stop() {
        pg.stop();
    }

    @BeforeEach
    void newEnvelope() {
        envelope = "IT-" + (++envelopeSeq);
    }

    private JdbcSpendAuthority authority(String cap, int maxRequests, int maxIn, int maxOut) {
        owner.update("INSERT INTO fin.envelope (id, cap_usd, max_requests, max_input_tokens, max_output_tokens)"
                + " VALUES (?, ?::numeric, ?, ?, ?)", envelope, cap, maxRequests, maxIn, maxOut);
        return new JdbcSpendAuthority(appDs, new SpendAuthority.Identity("kf_demo01_finance", envelope));
    }

    /** 1000 tokens de entrada (0,001 USD) + 1000 de saída (0,005 USD) = 0,006 USD por reserva. */
    private static SpendAuthority.Reservation reserve(SpendAuthority a) {
        return a.reserve(PROVIDER, MODEL, 1000, 1000, "IT");
    }

    @Test
    void reservaPreventivaELiquidacaoPeloCustoReal() {
        JdbcSpendAuthority a = authority("1.00", 100, 10_000, 2048);
        SpendAuthority.Reservation r = reserve(a);
        assertThat(r.reservedUsd()).isEqualByComparingTo("0.006");
        assertThat(a.status().committedUsd()).isEqualByComparingTo("0.006");
        assertThat(a.status().unsettledReservations()).isEqualTo(1);

        BigDecimal actual = a.settle(r, 400, 100, MODEL);
        assertThat(actual).isEqualByComparingTo("0.0009"); // 400×1 + 100×5 por milhão
        SpendAuthority.Status s = a.status();
        assertThat(s.committedUsd()).isEqualByComparingTo("0.0009");
        assertThat(s.unsettledReservations()).isZero();
        assertThat(s.trippedReason()).isNull();
    }

    @Test
    void bloqueiaAntesDeUltrapassarOTecto() {
        JdbcSpendAuthority a = authority("0.020", 100, 10_000, 2048);
        reserve(a);
        reserve(a);
        reserve(a); // 0,018
        assertThatThrownBy(() -> reserve(a)).isInstanceOf(SpendRefusedException.class)
                .hasMessageContaining("KF_FIN_CAP");
        assertThat(a.status().committedUsd()).isEqualByComparingTo("0.018");
        assertThat(a.status().requests()).isEqualTo(3);
    }

    @Test
    void reservasPorLiquidarContamPeloValorReservado() {
        JdbcSpendAuthority a = authority("0.012", 100, 10_000, 2048);
        reserve(a); // nunca liquidada (p. ex. processo terminado a meio)
        SpendAuthority.Reservation r2 = reserve(a);
        a.settle(r2, 10, 10, MODEL);
        SpendAuthority.Status s = a.status();
        assertThat(s.unsettledReservations()).isEqualTo(1);
        assertThat(s.unsettledUsd()).isEqualByComparingTo("0.006");
        // 0,006 por liquidar + 0,00006 liquidado: outra reserva de 0,006 ultrapassaria 0,012.
        assertThatThrownBy(() -> reserve(a)).hasMessageContaining("KF_FIN_CAP");
    }

    @Test
    void pedidosConcorrentesNuncaUltrapassamOTecto() throws Exception {
        JdbcSpendAuthority a = authority("0.060", 1000, 10_000, 2048); // cabem exactamente 10 reservas
        int threads = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            fs.add(pool.submit((Callable<Void>) () -> {
                go.await();
                try {
                    reserve(a);
                    accepted.incrementAndGet();
                } catch (SpendRefusedException e) {
                    refused.incrementAndGet();
                }
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : fs) {
            f.get();
        }
        pool.shutdown();
        assertThat(accepted.get()).isEqualTo(10);
        assertThat(refused.get()).isEqualTo(30);
        assertThat(a.status().committedUsd()).isEqualByComparingTo("0.060");
    }

    @Test
    void limitesDePedidosETokens() {
        JdbcSpendAuthority a = authority("10.00", 2, 1000, 1000);
        assertThatThrownBy(() -> a.reserve(PROVIDER, MODEL, 1001, 10, "IT")).hasMessageContaining("KF_FIN_INPUT_LIMIT");
        assertThatThrownBy(() -> a.reserve(PROVIDER, MODEL, 10, 1001, "IT")).hasMessageContaining("KF_FIN_OUTPUT_LIMIT");
        assertThatThrownBy(() -> a.reserve(PROVIDER, "outro-modelo", 10, 10, "IT"))
                .hasMessageContaining("KF_FIN_UNKNOWN_MODEL");
        assertThatThrownBy(() -> a.reserve(PROVIDER, MODEL, 10, 10, " ")).hasMessageContaining("KF_FIN_NO_PURPOSE");
        a.reserve(PROVIDER, MODEL, 10, 10, "IT");
        a.reserve(PROVIDER, MODEL, 10, 10, "IT");
        assertThatThrownBy(() -> a.reserve(PROVIDER, MODEL, 10, 10, "IT")).hasMessageContaining("KF_FIN_REQUEST_LIMIT");
    }

    @Test
    void liquidacaoAcimaDaReservaDisparaOEnvelope() {
        JdbcSpendAuthority a = authority("10.00", 100, 10_000, 2048);
        SpendAuthority.Reservation r = a.reserve(PROVIDER, MODEL, 100, 100, "IT");
        a.settle(r, 5000, 100, MODEL); // entrada real acima do limite reservado
        assertThat(a.status().trippedReason()).contains("acima da reserva");
        assertThatThrownBy(() -> reserve(a)).hasMessageContaining("KF_FIN_TRIPPED");
    }

    @Test
    void modeloReportadoDiferenteDisparaOEnvelope() {
        JdbcSpendAuthority a = authority("10.00", 100, 10_000, 2048);
        SpendAuthority.Reservation r = reserve(a);
        a.settle(r, 10, 10, "claude-outro");
        assertThat(a.status().trippedReason()).contains("modelo reportado");
        assertThatThrownBy(() -> reserve(a)).hasMessageContaining("KF_FIN_TRIPPED");
    }

    @Test
    void falhaFicaCobradaPeloValorReservadoEReservaNaoSeFechaDuasVezes() {
        JdbcSpendAuthority a = authority("10.00", 100, 10_000, 2048);
        SpendAuthority.Reservation r = reserve(a);
        assertThat(a.fail(r, "timeout")).isEqualByComparingTo("0.006");
        assertThat(a.status().failedUsd()).isEqualByComparingTo("0.006");
        assertThatThrownBy(() -> a.settle(r, 1, 1, MODEL)).hasMessageContaining("KF_FIN_CLOSED");
    }

    @Test
    void identidadeDiferenteRecusaSemOperar() {
        authority("10.00", 100, 10_000, 2048);
        JdbcSpendAuthority wrongDb = new JdbcSpendAuthority(appDs, new SpendAuthority.Identity("outra_base", envelope));
        JdbcSpendAuthority wrongEnv = new JdbcSpendAuthority(appDs,
                new SpendAuthority.Identity("kf_demo01_finance", "INEXISTENTE"));
        assertThatThrownBy(() -> reserve(wrongDb)).isInstanceOf(SpendRefusedException.class)
                .hasMessageContaining("não verificada");
        assertThatThrownBy(() -> reserve(wrongEnv)).isInstanceOf(SpendRefusedException.class);
        assertThat(owner.queryForObject("SELECT count(*) FROM fin.entry WHERE envelope_id = ?", Integer.class,
                envelope)).isZero();
    }

    @Test
    void papelDaAplicacaoSoExecutaAsOperacoesControladas() {
        authority("10.00", 100, 10_000, 2048);
        JdbcTemplate app = new JdbcTemplate(appDs);
        assertThatThrownBy(() -> app.queryForList("SELECT * FROM fin.entry")).rootCause().hasMessageContaining("permission");
        assertThatThrownBy(() -> app.update("UPDATE fin.envelope SET cap_usd = 999"))
                .rootCause().hasMessageContaining("permission");
        assertThatThrownBy(() -> app.update("INSERT INTO fin.price VALUES ('x','y',0.1,0.1,'x')"))
                .rootCause().hasMessageContaining("permission");
        assertThatThrownBy(() -> app.queryForList("SELECT * FROM fin.reconcile(?, now() - interval '1 day', now(),"
                + " 0, 'x')", envelope)).rootCause().hasMessageContaining("permission");
        assertThatThrownBy(() -> app.queryForObject("SELECT fin.committed(?)", BigDecimal.class, envelope))
                .rootCause().hasMessageContaining("permission");
    }

    @Test
    void envelopeEPrecosImutaveis() {
        authority("10.00", 100, 10_000, 2048);
        assertThatThrownBy(() -> owner.update("UPDATE fin.envelope SET cap_usd = 999 WHERE id = ?", envelope))
                .rootCause().hasMessageContaining("KF_FIN_IMMUTABLE");
        assertThatThrownBy(() -> owner.update("UPDATE fin.price SET output_usd_per_mtok = 0.01"))
                .rootCause().hasMessageContaining("KF_FIN_IMMUTABLE");
        assertThatThrownBy(() -> owner.update("DELETE FROM fin.entry")).rootCause().hasMessageContaining("KF_FIN_IMMUTABLE");
    }

    @Test
    void reconciliacaoComAFacturacaoDoFornecedor() {
        JdbcSpendAuthority a = authority("10.00", 100, 10_000, 2048);
        Timestamp from = Timestamp.from(Instant.now().minusSeconds(60));
        a.settle(reserve(a), 400, 100, MODEL); // 0,0009
        a.fail(reserve(a), "timeout"); // 0,006 conservador
        reserve(a); // por liquidar: fora do valor registado, contado à parte
        Timestamp to = Timestamp.from(Instant.now().plusSeconds(60));
        Map<String, Object> rec = owner.queryForMap("SELECT * FROM fin.reconcile(?, ?, ?, ?::numeric, 'consola')",
                envelope, from, to, "0.0009");
        assertThat((BigDecimal) rec.get("ledger_usd")).isEqualByComparingTo("0.0069");
        assertThat((BigDecimal) rec.get("difference_usd")).isEqualByComparingTo("-0.006");
        assertThat(rec.get("unsettled")).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM fin.entry WHERE envelope_id = ?"
                + " AND reconciliation_id IS NOT NULL", Integer.class, envelope)).isEqualTo(2);
    }

    // ── Contador por tentativa (SpendMeter) sobre a autoridade real ─────────────────────────────────────────────

    @Test
    void recusaDaReservaImpedeOEnvio() {
        SpendMeter meter = new SpendMeter(authority("0.001", 100, 10_000, 2048));
        AtomicInteger sent = new AtomicInteger();
        assertThatThrownBy(() -> meter.attempt(PROVIDER, MODEL, new AIRequest("pergunta"), null, 1024, () -> {
            sent.incrementAndGet();
            return null;
        })).isInstanceOf(SpendRefusedException.class);
        assertThat(sent.get()).isZero();
    }

    @Test
    void tentativaContabilizadaLiquidaComOConsumoReportado() {
        JdbcSpendAuthority a = authority("1.00", 100, 10_000, 2048);
        SpendMeter meter = new SpendMeter(a);
        AIResponse resp = new AIResponse(PROVIDER, MODEL, "ok", 12, 3, 5);
        AIResponse out = meter.attempt(PROVIDER, MODEL, new AIRequest("sys", "pergunta"), "sys", 1024,
                () -> new SpendMeter.Metered(resp, 12L, 3L, MODEL));
        assertThat(out).isSameAs(resp);
        assertThat(a.status().settledUsd()).isEqualByComparingTo("0.000027"); // 12×1 + 3×5 por milhão
    }

    @Test
    void envioFalhadoOuSemConsumoReportadoFicaCobradoPeloReservado() {
        JdbcSpendAuthority a = authority("1.00", 100, 10_000, 2048);
        SpendMeter meter = new SpendMeter(a);
        assertThatThrownBy(() -> meter.attempt(PROVIDER, MODEL, new AIRequest("p"), null, 100, () -> {
            throw new IllegalStateException("rede");
        })).isInstanceOf(IllegalStateException.class);
        meter.attempt(PROVIDER, MODEL, new AIRequest("p"), null, 100,
                () -> new SpendMeter.Metered(new AIResponse(PROVIDER, MODEL, "ok", 0, 0, 1), null, null, MODEL));
        SpendAuthority.Status s = a.status();
        assertThat(s.unsettledReservations()).isZero();
        assertThat(s.failedUsd()).isEqualByComparingTo(s.committedUsd());
        assertThat(s.requests()).isEqualTo(2);
    }
}
