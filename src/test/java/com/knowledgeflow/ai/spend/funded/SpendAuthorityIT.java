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

    static final PostgreSQLContainer<?> pg = PgContainers.pgvector().withDatabaseName("kf_l6_ensaio");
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
        owner.update("INSERT INTO fin.price VALUES (?, ?, 1.000000, 5.000000, 1000, 'teste')", PROVIDER, MODEL);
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

    static final int IN_FLIGHT = 50;
    static final int CONTEXT_WINDOW = 1000; // preço de teste

    /** Pior caso de uma tentativa no preço de teste: janela de contexto inteira + max_tokens. */
    /** Pior caso de uma reserva com {@code maxOut} de saída: janela de contexto inteira + maxOut. */
    static BigDecimal worstOf(int maxOut) {
        return worst(maxOut);
    }

    static BigDecimal worst(int maxOut) {
        return new BigDecimal(CONTEXT_WINDOW).add(new BigDecimal(maxOut).multiply(new BigDecimal(5)))
                .divide(new BigDecimal(1_000_000));
    }

    /**
     * Envelope cujo valor disponível para reservas é {@code available}: o tecto na base é esse valor mais a margem
     * exigida pela autoridade (IN_FLIGHT × pior caso).
     */
    private JdbcSpendAuthority authority(String available, int maxRequests, int maxIn, int maxOut) {
        BigDecimal margin = worst(maxOut).multiply(new BigDecimal(IN_FLIGHT));
        return authority(new BigDecimal(available).add(margin).toPlainString(), maxRequests, maxIn, maxOut,
                margin.toPlainString(), IN_FLIGHT);
    }

    private JdbcSpendAuthority authority(String cap, int maxRequests, int maxIn, int maxOut, String margin,
            int maxInFlight) {
        owner.update("INSERT INTO fin.envelope (id, cap_usd, max_requests, max_input_tokens, max_output_tokens,"
                + " safety_margin_usd, max_in_flight) VALUES (?, ?::numeric, ?, ?, ?, ?::numeric, ?)",
                envelope, cap, maxRequests, maxIn, maxOut, margin, maxInFlight);
        return new JdbcSpendAuthority(appDs, new SpendAuthority.Identity("kf_l6_ensaio", envelope,
                new BigDecimal(cap)));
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
        // Pior caso absoluto no preço de teste: janela 1000 + 1000 de saída reservada = 0,006 (≥ reservado).
        assertThat(a.fail(r, "timeout")).isEqualByComparingTo(worstOf(1000));
        assertThat(a.status().failedUsd()).isEqualByComparingTo(worstOf(1000));
        assertThatThrownBy(() -> a.settle(r, 1, 1, MODEL)).hasMessageContaining("KF_FIN_CLOSED");
    }

    @Test
    void identidadeDiferenteRecusaSemOperar() {
        authority("10.00", 100, 10_000, 2048);
        BigDecimal cap = new BigDecimal("10.00");
        JdbcSpendAuthority wrongDb = new JdbcSpendAuthority(appDs,
                new SpendAuthority.Identity("outra_base", envelope, cap));
        JdbcSpendAuthority wrongEnv = new JdbcSpendAuthority(appDs,
                new SpendAuthority.Identity("kf_l6_ensaio", "INEXISTENTE", cap));
        // Envelope com o nome esperado mas tecto diferente do autorizado: recusado.
        JdbcSpendAuthority wrongCap = new JdbcSpendAuthority(appDs,
                new SpendAuthority.Identity("kf_l6_ensaio", envelope, new BigDecimal("9.99")));
        assertThatThrownBy(() -> reserve(wrongDb)).isInstanceOf(SpendRefusedException.class)
                .hasMessageContaining("não verificada");
        assertThatThrownBy(() -> reserve(wrongEnv)).isInstanceOf(SpendRefusedException.class);
        assertThatThrownBy(() -> reserve(wrongCap)).isInstanceOf(SpendRefusedException.class)
                .hasMessageContaining("não verificada");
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
        assertThatThrownBy(() -> app.update("INSERT INTO fin.price VALUES ('x','y',0.1,0.1,1,'x')"))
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
        a.fail(reserve(a), "timeout"); // pior caso 0,006
        Timestamp to = closePeriod();
        // Facturado abaixo do registado: diferença registada, sem ajuste nem disparo (nada é devolvido).
        Map<String, Object> rec = owner.queryForMap("SELECT * FROM fin.reconcile(?, ?, ?, ?::numeric, 'consola')",
                envelope, from, to, "0.0009");
        assertThat((BigDecimal) rec.get("ledger_usd")).isEqualByComparingTo("0.0069");
        assertThat((BigDecimal) rec.get("difference_usd")).isEqualByComparingTo("-0.006");
        assertThat(a.status().committedUsd()).isEqualByComparingTo("0.0069");
        assertThat((BigDecimal) rec.get("adjustment_usd")).isEqualByComparingTo("0");
        assertThat(owner.queryForObject("SELECT count(*) FROM fin.entry WHERE envelope_id = ?"
                + " AND reconciliation_id IS NOT NULL", Integer.class, envelope)).isEqualTo(2);
        assertThat(a.status().trippedReason()).isNull();
        // Período sobreposto: recusado.
        assertThatThrownBy(() -> owner.queryForMap("SELECT * FROM fin.reconcile(?, ?, ?, 0, 'consola')", envelope,
                from, to)).rootCause().hasMessageContaining("KF_FIN_OVERLAP");
    }

    @Test
    void facturacaoAcimaDoRegistadoContaNoComprometidoEDisparaOEnvelope() {
        JdbcSpendAuthority a = authority("10.00", 100, 10_000, 2048);
        Timestamp from = Timestamp.from(Instant.now().minusSeconds(60));
        a.settle(reserve(a), 400, 100, MODEL); // registado 0,0009
        Timestamp to = closePeriod();
        owner.queryForMap("SELECT * FROM fin.reconcile(?, ?, ?, 0.5, 'consola')", envelope, from, to);
        SpendAuthority.Status s = a.status();
        assertThat(s.committedUsd()).isEqualByComparingTo("0.5"); // 0,0009 + ajuste 0,4991
        assertThat(s.trippedReason()).contains("facturação");
        assertThatThrownBy(() -> reserve(a)).hasMessageContaining("KF_FIN_TRIPPED");
    }

    @Test
    void reconciliacaoRecusaPeriodoComReservasPorLiquidar() {
        JdbcSpendAuthority a = authority("10.00", 100, 10_000, 2048);
        Timestamp from = Timestamp.from(Instant.now().minusSeconds(60));
        reserve(a);
        Timestamp to = closePeriod();
        assertThatThrownBy(() -> owner.queryForMap("SELECT * FROM fin.reconcile(?, ?, ?, 0, 'consola')", envelope,
                from, to)).rootCause().hasMessageContaining("KF_FIN_UNSETTLED");
    }

    @Test
    void reconciliacaoRecusaPeriodoAindaAberto() {
        authority("10.00", 100, 10_000, 2048);
        Timestamp from = Timestamp.from(Instant.now().minusSeconds(60));
        Timestamp future = Timestamp.from(Instant.now().plusSeconds(60));
        assertThatThrownBy(() -> owner.queryForMap("SELECT * FROM fin.reconcile(?, ?, ?, 0, 'consola')", envelope,
                from, future)).rootCause().hasMessageContaining("KF_FIN_OPEN_PERIOD");
    }

    @Test
    void precosComMaisDeSeisCasasRecusadosEEnvelopeKfDemo01SoComQuarentaDolares() {
        // Mais de seis casas: recusado, nunca arredondado (um arredondamento para baixo subestimaria as reservas).
        assertThatThrownBy(() -> owner.update("INSERT INTO fin.price VALUES ('p', 'sete-casas', 0.0000015, 1, 1000, 'x')"))
                .rootCause().hasMessageContaining("price_input_usd_per_mtok_check");
        assertThatThrownBy(() -> owner.update("INSERT INTO fin.envelope (id, cap_usd, max_requests, max_input_tokens,"
                + " max_output_tokens, safety_margin_usd, max_in_flight) VALUES ('KF-DEMO-01', 41, 1, 1, 1, 0, 1)"))
                .rootCause().hasMessageContaining("kf_demo01_cap");
    }

    /** Fecha o período no passado: espera que o relógio da base passe o fim. */
    private static Timestamp closePeriod() {
        Timestamp to = owner.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        owner.execute("SELECT pg_sleep(0.01)");
        return to;
    }

    @Test
    void margemDeSegurancaETentativasEmSimultaneo() {
        String m2 = worst(2048).multiply(new BigDecimal(2)).toPlainString();
        JdbcSpendAuthority a = authority(new BigDecimal("0.012").add(new BigDecimal(m2)).toPlainString(), 100,
                10_000, 2048, m2, 2);
        reserve(a);
        reserve(a); // 0,012 = tecto − margem
        assertThatThrownBy(() -> reserve(a)).hasMessageContaining("KF_FIN_IN_FLIGHT");
        newEnvelope();
        String m10 = worst(2048).multiply(new BigDecimal(10)).toPlainString();
        JdbcSpendAuthority b = authority(new BigDecimal("0.012").add(new BigDecimal(m10)).toPlainString(), 100,
                10_000, 2048, m10, 10);
        b.settle(reserve(b), 1000, 1000, MODEL);
        b.settle(reserve(b), 1000, 1000, MODEL);
        assertThatThrownBy(() -> reserve(b)).hasMessageContaining("KF_FIN_CAP"); // 0,018 > 0,012
    }

    @Test
    void custosDesconhecidosSucessivosNaoAcumulamSubavaliacao() {
        // Reserva pequena (estimativa 10 tokens) mas pior caso = janela 1000 + 100 de saída = 0,0015 por tentativa.
        JdbcSpendAuthority a = authority("0.0045", 100, 10_000, 2048);
        for (int i = 0; i < 3; i++) {
            SpendAuthority.Reservation r = a.reserve(PROVIDER, MODEL, 10, 100, "IT");
            assertThat(r.reservedUsd()).isEqualByComparingTo("0.00051");
            assertThat(a.fail(r, "sem resposta")).isEqualByComparingTo("0.0015");
        }
        // 3 × 0,0015 = 0,0045: o disponível esgotou pelo pior caso, não pela estimativa (3 × 0,00051).
        assertThat(a.status().committedUsd()).isEqualByComparingTo("0.0045");
        assertThatThrownBy(() -> a.reserve(PROVIDER, MODEL, 10, 100, "IT")).hasMessageContaining("KF_FIN_CAP");
        // Liquidação sem contagens: também pelo pior caso.
        newEnvelope();
        JdbcSpendAuthority b = authority("1.00", 100, 10_000, 2048);
        SpendMeter meter = new SpendMeter(b);
        meter.attempt(PROVIDER, MODEL, new AIRequest("p"), null, 100,
                () -> new SpendMeter.Metered(new AIResponse(PROVIDER, MODEL, "ok", 0, 0, 1), null, null, MODEL));
        assertThat(b.status().failedUsd()).isEqualByComparingTo("0.0015");
    }

    @Test
    void margemInferiorAoPiorCasoDasTentativasEmSimultaneoRecusaTudo() {
        // 4 tentativas × pior caso (1000 + 2048×5 por milhão = 0,01124) = 0,04496 > margem 0,04.
        JdbcSpendAuthority a = authority("10.00", 100, 10_000, 2048, "0.04", 4);
        assertThatThrownBy(() -> reserve(a)).hasMessageContaining("KF_FIN_MARGIN");
    }

    @Test
    void custoSemArredondamento() {
        JdbcSpendAuthority a = authority("10.00", 100, 10_000, 2048);
        SpendAuthority.Reservation r = a.reserve(PROVIDER, MODEL, 1, 1, "IT");
        assertThat(r.reservedUsd()).isEqualByComparingTo("0.000006");
        assertThat(a.settle(r, 1, 0, MODEL)).isEqualByComparingTo("0.000001");
        SpendAuthority.Reservation r2 = a.reserve(PROVIDER, MODEL, 1, 1, "IT");
        a.settle(r2, 0, 0, MODEL);
        assertThat(a.status().settledUsd()).isEqualByComparingTo("0.000001");
        // Um preço de 0,25 USD/MTok com 1 token dá 0,00000025 — não arredonda a zero.
        owner.update("INSERT INTO fin.price VALUES (?, 'modelo-barato', 0.25, 0.25, 1000, 'teste')", PROVIDER);
        assertThat(a.reserve(PROVIDER, "modelo-barato", 1, 1, "IT").reservedUsd()).isEqualByComparingTo("0.0000005");
    }

    @Test
    void entradasSoMudamPelasTransicoesPermitidas() {
        JdbcSpendAuthority a = authority("10.00", 100, 10_000, 2048);
        SpendAuthority.Reservation r = reserve(a);
        assertThatThrownBy(() -> owner.update("UPDATE fin.entry SET reserved_usd = 0 WHERE id = ?", r.id()))
                .rootCause().hasMessageContaining("KF_FIN_IMMUTABLE");
        a.settle(r, 10, 10, MODEL);
        assertThatThrownBy(() -> owner.update("UPDATE fin.entry SET charged_usd = 0 WHERE id = ?", r.id()))
                .rootCause().hasMessageContaining("KF_FIN_IMMUTABLE");
        assertThatThrownBy(() -> owner.update("UPDATE fin.entry SET status = 'RESERVED' WHERE id = ?", r.id()))
                .rootCause().hasMessageContaining("KF_FIN_IMMUTABLE");
        for (String table : List.of("entry", "envelope", "price", "reconciliation")) {
            assertThatThrownBy(() -> owner.execute("TRUNCATE fin." + table + " CASCADE"))
                    .rootCause().hasMessageContaining("KF_FIN_IMMUTABLE");
        }
    }

    @Test
    void scriptDoEnvelopeConstituiOsQuarentaDolares() throws Exception {
        // Base nova, só com os dois scripts operacionais: o envelope KF-DEMO-01 tem o tecto exacto de 40 USD.
        try (PostgreSQLContainer<?> fresh = PgContainers.pgvector().withDatabaseName("kf_demo01_finance")) {
            fresh.start();
            try (Connection c = DriverManager.getConnection(fresh.getJdbcUrl(), fresh.getUsername(),
                    fresh.getPassword()); Statement st = c.createStatement()) {
                st.execute("CREATE ROLE kf_fin_app LOGIN PASSWORD '" + APP_PASSWORD + "'");
                st.execute(Files.readString(Path.of("src/main/resources/finance/kf-demo-01-finance.sql")));
                st.execute(Files.readString(Path.of("src/main/resources/finance/kf-demo-01-envelope.sql")));
            }
            PGSimpleDataSource ds = new PGSimpleDataSource();
            ds.setUrl(fresh.getJdbcUrl());
            ds.setUser("kf_fin_app");
            ds.setPassword(APP_PASSWORD);
            JdbcSpendAuthority a = new JdbcSpendAuthority(ds,
                    new SpendAuthority.Identity("kf_demo01_finance", "KF-DEMO-01", new BigDecimal("40.00")));
            SpendAuthority.Status s = a.status();
            assertThat(s.capUsd()).isEqualByComparingTo("40");
            assertThat(s.committedUsd()).isEqualByComparingTo("0");
            assertThat(a.reserve(PROVIDER, MODEL, 1000, 1024, "IT").reservedUsd())
                    .isEqualByComparingTo("0.00612"); // 1000×1 + 1024×5 por milhão
            // Só o envelope autorizado existe nesta autoridade.
            JdbcTemplate freshOwner = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    fresh.getJdbcUrl(), fresh.getUsername(), fresh.getPassword()));
            assertThatThrownBy(() -> freshOwner.update("INSERT INTO fin.envelope (id, cap_usd, max_requests,"
                    + " max_input_tokens, max_output_tokens, safety_margin_usd, max_in_flight)"
                    + " VALUES ('OUTRO', 1000, 1, 1, 1, 0, 1)"))
                    .rootCause().hasMessageContaining("KF_FIN_ENVELOPE_NOT_AUTHORIZED");
        }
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

    // ── Percurso completo: fornecedor Anthropic real (chave falsa) + autoridade real ──────────────────────────

    @Test
    void fornecedorRecusaAntesDoEnvioQuandoOEnvelopeNaoChega() {
        // Disponível 0,001 USD; o pedido mais pequeno reserva ≥ 64 + bytes de entrada e 1024 de saída (> 0,005).
        JdbcSpendAuthority a = authority("0.001", 100, 10_000, 2048);
        var props = new com.knowledgeflow.ai.AIProperties("anthropic", Map.of("anthropic",
                new com.knowledgeflow.ai.AIProperties.ProviderConfig(true, "sk-ant-chave-falsa-sem-valor", MODEL, 1024)));
        var http = new com.knowledgeflow.ai.AIHttpProperties(null, null,
                new com.knowledgeflow.ai.AIHttpProperties.Retry(3, java.time.Duration.ZERO));
        var provider = new com.knowledgeflow.ai.provider.anthropic.AnthropicProvider(props, http, new SpendMeter(a),
                true);
        assertThat(provider.spendMetered()).isTrue();
        assertThatThrownBy(() -> provider.generate(new AIRequest("sistema", "Pergunta de ensaio")))
                .isInstanceOf(SpendRefusedException.class).hasMessageContaining("KF_FIN_CAP");
        // Nada enviado: nenhuma reserva aceite, nenhuma falha de autenticação do fornecedor (a chave é falsa), e a
        // recusa não é repetida pela política de repetições.
        SpendAuthority.Status s = a.status();
        assertThat(s.requests()).isZero();
        assertThat(s.committedUsd()).isEqualByComparingTo("0");
    }
}
