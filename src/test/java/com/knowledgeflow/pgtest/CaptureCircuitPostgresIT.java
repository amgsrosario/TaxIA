package com.knowledgeflow.pgtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.knowledgeflow.capture.CaptureController;
import com.knowledgeflow.capture.CaptureController.AcquiredItem;
import com.knowledgeflow.capture.CaptureController.CircuitEntry;
import com.knowledgeflow.capture.CaptureRunGate;
import com.knowledgeflow.common.error.BusinessException;
import com.knowledgeflow.ingestion.atfaq.AtFaqImportService.AtFaqRunResult;
import com.knowledgeflow.ingestion.atfaq.AtFaqRunStatus;
import com.knowledgeflow.knowledge.dto.ImportReport;
import com.knowledgeflow.knowledge.service.KnowledgeQuestionAnswerImportService;
import com.knowledgeflow.organizations.entity.Organization;
import com.knowledgeflow.organizations.repository.OrganizationRepository;
import com.knowledgeflow.security.AuthenticatedUser;
import com.knowledgeflow.security.AuthenticatedUserContext;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * KF-CAP-01 — circuito experimental de captação sobre PostgreSQL real e a fonte simulada (as mesmas páginas fictícias
 * de {@code examples/kf-cap-01/fonte-simulada}, servidas localmente). Zero pedidos externos.
 * <p>
 * Prova: recolha e repetição sem duplicados; novos, alterados (versão anterior preservada) e possivelmente retirados
 * (após duas ausências); proveniência; importação JSON e repetição sem duplicados; duplicados exactos e linhas
 * inválidas detectados; entrada no circuito comum sem promoção; prevenção de execuções sobrepostas e retoma depois de
 * uma execução interrompida.
 */
@SpringBootTest
@ActiveProfiles("pgtest")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CaptureCircuitPostgresIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = PgContainers.pgvector();

    static final String PREFIX = "/pt/apoio_contribuinte/questoes_frequentes";
    static final Path PAGES = Path.of("examples/kf-cap-01/fonte-simulada");
    static final Map<String, String> routes = new ConcurrentHashMap<>();
    static final List<String> requestLog = new CopyOnWriteArrayList<>();
    static HttpServer server;
    static String baseUrl;

    static {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                requestLog.add(exchange.getRequestHeaders().getFirst("Host") + path);
                String page = routes.get(path);
                if (page == null) {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                byte[] body = Files.readString(PAGES.resolve(page), StandardCharsets.UTF_8).replace("BASE_URL", baseUrl)
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
                exchange.close();
            });
            server.start();
            baseUrl = "http://localhost:" + server.getAddress().getPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Estado 1 da fonte simulada (o mesmo de scripts/kf-cap-01/fonte_simulada.py). */
    static void state(int n) {
        routes.put(PREFIX + "/Pages/faqs.aspx", "index.html");
        routes.put(PREFIX + "/pages/faqs-90001.aspx", "categoria-deducao.html");
        routes.put(PREFIX + "/pages/faqs-90002.aspx", n == 1 ? "categoria-taxas.html" : "categoria-taxas-v2.html");
        routes.put(PREFIX + "/pages/faqs-90004.aspx", "categoria-faturacao.html");
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("knowledgeflow.ingestion.at-faq.enabled", () -> "true");
        r.add("knowledgeflow.ingestion.at-faq.base-url", () -> baseUrl);
        r.add("knowledgeflow.ingestion.at-faq.allowed-hosts", () -> "localhost");
        r.add("knowledgeflow.ingestion.at-faq.delay-ms", () -> "0");
        r.add("knowledgeflow.ingestion.at-faq.max-retries", () -> "0");
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @Autowired CaptureRunGate gate;
    @Autowired KnowledgeQuestionAnswerImportService importService;
    @Autowired OrganizationRepository organizations;
    @Autowired com.knowledgeflow.users.repository.UserRepository users;
    @Autowired org.springframework.context.ApplicationContext context;
    @Autowired JdbcTemplate jdbc;

    Organization org;
    UUID adminId;
    CaptureController controller;

    @BeforeAll
    void setUp() {
        org = organizations.save(new Organization("Org KF-CAP-01", null));
        adminId = users.save(new com.knowledgeflow.users.entity.User("cap01-admin@ensaio.test", "Admin KF-CAP-01",
                "not-a-real-hash")).getId();
        AuthenticatedUserContext auth = Mockito.mock(AuthenticatedUserContext.class);
        Mockito.when(auth.getRequiredUser()).thenReturn(new AuthenticatedUser(adminId, org.getId(),
                "cap01-admin@ensaio.test", List.of("ADMIN")));
        controller = new CaptureController(context.getBean(com.knowledgeflow.capture.CaptureProperties.class),
                context.getBean(com.knowledgeflow.ingestion.atfaq.AtFaqProperties.class), gate,
                context.getBean(com.knowledgeflow.capture.CaptureScheduler.class),
                context.getBean(com.knowledgeflow.ingestion.atfaq.AtFaqRawItemRepository.class),
                context.getBean(com.knowledgeflow.ingestion.atfaq.AtFaqIngestionRunRepository.class),
                context.getBean(com.knowledgeflow.knowledge.repository.KnowledgeQuestionAnswerRepository.class), auth);
        state(1);
    }

    private AtFaqRunResult collect() {
        return controller.collect(null);
    }

    private Map<String, List<AcquiredItem>> byFaq() {
        return controller.acquired().stream().collect(Collectors.groupingBy(AcquiredItem::officialFaqId));
    }

    @Test
    @Order(1)
    @DisplayName("Recolha inicial: FAQ novas com proveniência; cada uma entra no circuito comum sem promoção")
    void initialCollection() {
        AtFaqRunResult r = collect();
        assertThat(r.status()).isEqualTo(AtFaqRunStatus.COMPLETED);
        assertThat(r.report().newItems()).isEqualTo(7);
        List<AcquiredItem> items = controller.acquired();
        assertThat(items).hasSize(7).allSatisfy(i -> {
            assertThat(i.current()).isTrue();
            assertThat(i.sourceUrl()).startsWith(baseUrl + PREFIX);
            assertThat(i.fetchedAt()).isNotNull();
            assertThat(i.contentHash()).hasSize(64);
            assertThat(i.circuit()).isNotNull();
            assertThat(i.circuit().curationStatus()).isNotEqualTo("VALIDATED");
            assertThat(i.circuit().published()).isFalse();
            assertThat(i.circuit().usableInAnswers()).isFalse();
        });
        assertThat(controller.circuit()).hasSize(7);
        // Zero pedidos fora da fonte local.
        assertThat(requestLog).allMatch(p -> p.startsWith("localhost:"));
    }

    @Test
    @Order(2)
    @DisplayName("Repetição sem alterações na fonte: nenhuma duplicação")
    void repeatWithoutDuplicates() {
        AtFaqRunResult r = collect();
        assertThat(r.report().newItems()).isZero();
        assertThat(r.report().changedItems()).isZero();
        assertThat(controller.acquired()).hasSize(7);
        assertThat(controller.circuit()).hasSize(7);
    }

    @Test
    @Order(3)
    @DisplayName("Fonte alterada: 4001 alterada (versão anterior preservada), 4005 nova, 4003 ausente uma vez")
    void changedSource() {
        state(2);
        AtFaqRunResult r = collect();
        assertThat(r.report().newItems()).isEqualTo(1);
        assertThat(r.report().changedItems()).isEqualTo(1);
        Map<String, List<AcquiredItem>> faq = byFaq();
        List<AcquiredItem> v4001 = faq.get("4001");
        assertThat(v4001).hasSize(2);
        assertThat(v4001.stream().filter(AcquiredItem::current)).singleElement()
                .satisfies(c -> {
                    assertThat(c.ingestionStatus()).isEqualTo("CHANGED_AT_SOURCE");
                    assertThat(c.previousVersionId()).isNotNull();
                });
        assertThat(v4001.stream().filter(i -> !i.current())).singleElement()
                .satisfies(old -> assertThat(old.answer()).doesNotContain("Lei n.º 24/2026"));
        assertThat(faq.get("4005")).singleElement().satisfies(n -> assertThat(n.ingestionStatus()).isEqualTo("IMPORTED"));
        assertThat(faq.get("4003")).singleElement().satisfies(m -> {
            assertThat(m.consecutiveMisses()).isEqualTo(1);
            assertThat(m.ingestionStatus()).isNotEqualTo("POSSIBLY_REMOVED");
        });
    }

    @Test
    @Order(4)
    @DisplayName("Segunda ausência consecutiva: 4003 potencialmente retirada; nada é apagado")
    void possiblyRemoved() {
        collect();
        AcquiredItem m = byFaq().get("4003").get(0);
        assertThat(m.ingestionStatus()).isEqualTo("POSSIBLY_REMOVED");
        assertThat(m.sourceRemoved()).isTrue();
        assertThat(m.circuit()).isNotNull();
        assertThat(m.circuit().usableInAnswers()).isFalse();
    }

    @Test
    @Order(5)
    @DisplayName("Importação JSON: válidas entram no circuito; duplicado exacto e linha inválida detectados; repetição idempotente")
    void bulkImport() throws IOException {
        ImportReport first = importJson("importacao-ensaio.json");
        assertThat(first.imported()).isEqualTo(3);
        assertThat(first.duplicated()).isEqualTo(1);
        assertThat(first.invalid()).isEqualTo(1);
        ImportReport again = importJson("importacao-ensaio.json");
        assertThat(again.imported()).isZero();
        List<CircuitEntry> imported = controller.circuit().stream()
                .filter(e -> e.sourceSystem().equals("kf-cap-01-importacao")).toList();
        assertThat(imported).hasSize(3).allSatisfy(e -> {
            assertThat(e.curationStatus()).isEqualTo("IMPORTED");
            assertThat(e.usableInAnswers()).isFalse();
        });
        ImportReport v2 = importJson("importacao-ensaio-v2.json");
        assertThat(v2.imported()).isEqualTo(1); // SIM-IMP-006
        assertThat(controller.circuit().stream().filter(e -> e.sourceSystem().equals("kf-cap-01-importacao")))
                .hasSize(4);
    }

    private ImportReport importJson(String name) throws IOException {
        try (InputStream in = Files.newInputStream(Path.of("examples/kf-cap-01", name))) {
            return importService.importJson(org.getId(), adminId, "kf-cap-01-importacao", in, false, 0);
        }
    }

    @Test
    @Order(6)
    @DisplayName("Exclusão atómica entre instâncias: com o bloqueio detido por outra sessão a recolha é recusada; libertado (fim ou morte do processo), retoma sem duplicar")
    void overlapAndResume() throws Exception {
        long key = com.knowledgeflow.capture.CaptureRunGate.key(org.getId());
        javax.sql.DataSource ds = context.getBean(javax.sql.DataSource.class);
        try (java.sql.Connection other = ds.getConnection()) { // outra instância (outra sessão da base)
            try (var ps = other.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                ps.setLong(1, key);
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(rs.getBoolean(1)).isTrue();
                }
            }
            assertThatThrownBy(this::collect).isInstanceOf(BusinessException.class).hasMessageContaining("em curso");
            // O endpoint antigo da recolha passa pela mesma exclusão.
            var legacy = new com.knowledgeflow.ingestion.atfaq.AtFaqIngestionController(
                    context.getBean(com.knowledgeflow.ingestion.atfaq.AtFaqImportService.class),
                    context.getBean(com.knowledgeflow.ingestion.atfaq.AtFaqIngestionRunRepository.class),
                    authFor(), gate);
            assertThatThrownBy(() -> legacy.importRun(null)).isInstanceOf(BusinessException.class)
                    .hasMessageContaining("em curso");
        } // sessão fechada: o bloqueio liberta-se como se a outra instância tivesse terminado
        int before = controller.acquired().size();
        AtFaqRunResult r = collect();
        assertThat(r.status()).isEqualTo(AtFaqRunStatus.COMPLETED);
        assertThat(r.report().newItems()).isZero();
        assertThat(controller.acquired()).hasSize(before);
    }

    private AuthenticatedUserContext authFor() {
        AuthenticatedUserContext auth = Mockito.mock(AuthenticatedUserContext.class);
        Mockito.when(auth.getRequiredUser()).thenReturn(new AuthenticatedUser(adminId, org.getId(),
                "cap01-admin@ensaio.test", List.of("ADMIN")));
        return auth;
    }
}
