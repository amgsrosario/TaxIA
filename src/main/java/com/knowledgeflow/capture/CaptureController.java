package com.knowledgeflow.capture;

import com.knowledgeflow.common.error.ApiErrorCode;
import com.knowledgeflow.common.error.BusinessException;
import com.knowledgeflow.ingestion.atfaq.AtFaqImportService.AtFaqRunResult;
import com.knowledgeflow.ingestion.atfaq.AtFaqIngestionRun;
import com.knowledgeflow.ingestion.atfaq.AtFaqIngestionRunRepository;
import com.knowledgeflow.ingestion.atfaq.AtFaqProperties;
import com.knowledgeflow.ingestion.atfaq.AtFaqRawItem;
import com.knowledgeflow.ingestion.atfaq.AtFaqRawItemRepository;
import com.knowledgeflow.knowledge.entity.KnowledgeQuestionAnswer;
import com.knowledgeflow.knowledge.enums.KnowledgeCurationStatus;
import com.knowledgeflow.knowledge.repository.KnowledgeQuestionAnswerRepository;
import com.knowledgeflow.security.AuthenticatedUser;
import com.knowledgeflow.security.AuthenticatedUserContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * KF-CAP-01 — aplicação experimental de captação. Não cria mecanismos novos de aquisição: a recolha é a das FAQ
 * ({@code AtFaqImportService}), a importação em massa é a de Q&A ({@code /api/v1/admin/knowledge/qa/import}). Aqui
 * expõe-se o que foi adquirido, a proveniência, a entrada no circuito comum e o agendamento. Nada é promovido: o
 * conteúdo adquirido só pode fundamentar respostas depois de validado e publicado pelo circuito de curadoria.
 */
@RestController
@RequestMapping("/api/v1/admin/capture")
@PreAuthorize("hasRole('ADMIN')")
public class CaptureController {

    private final CaptureProperties properties;
    private final AtFaqProperties atFaq;
    private final CaptureRunGate gate;
    private final CaptureScheduler scheduler;
    private final AtFaqRawItemRepository rawItems;
    private final AtFaqIngestionRunRepository runs;
    private final KnowledgeQuestionAnswerRepository qas;
    private final AuthenticatedUserContext auth;

    public CaptureController(CaptureProperties properties, AtFaqProperties atFaq, CaptureRunGate gate,
            CaptureScheduler scheduler, AtFaqRawItemRepository rawItems, AtFaqIngestionRunRepository runs,
            KnowledgeQuestionAnswerRepository qas, AuthenticatedUserContext auth) {
        this.properties = properties;
        this.atFaq = atFaq;
        this.gate = gate;
        this.scheduler = scheduler;
        this.rawItems = rawItems;
        this.runs = runs;
        this.qas = qas;
        this.auth = auth;
    }

    // ── Visão geral ────────────────────────────────────────────────────────────────────────────────────────────

    public record Overview(String sourceMode, String sourceLabel, boolean collectionAllowedHere, String sourceBaseUrl, List<String> allowedHosts,
            boolean collectionEnabled, String collectSourceSystem, List<String> importSources,
            CaptureScheduler.Status schedule, Integer simulatedSourceState, List<RunView> recentRuns) {}

    public record RunView(UUID id, String mode, String status, OffsetDateTime startedAt, OffsetDateTime finishedAt,
            String reportJson, String errorMessage) {}

    @GetMapping("/overview")
    @Transactional(readOnly = true)
    public Overview overview() {
        UUID org = auth.getRequiredUser().organizationId();
        List<RunView> recent = runs.findTop20ByOrganizationIdOrderByStartedAtDesc(org).stream()
                .map(CaptureController::view).toList();
        String label = properties.sourceMode() == CaptureProperties.SourceMode.SIMULADO
                ? "SIMULADO — conjunto experimental fictício servido localmente; não é conteúdo da AT"
                : "REAL — Portal das Finanças (AT), recolha autorizada (D2, 29/12/2026); reprodução com a fonte citada e"
                        + " para fins não comerciais";
        boolean allowedHere = properties.sourceMode() != CaptureProperties.SourceMode.REAL
                || org.equals(properties.realOrganizationId());
        return new Overview(properties.sourceMode().name(), label, allowedHere, atFaq.getBaseUrl(), atFaq.getAllowedHosts(),
                atFaq.isEnabled(), atFaq.getSourceSystem(), properties.importSources(), scheduler.status(),
                simulatedState(), recent);
    }

    private static RunView view(AtFaqIngestionRun r) {
        return new RunView(r.getId(), r.getMode().name(), r.getStatus().name(), r.getStartedAt(), r.getFinishedAt(),
                r.getReportJson(), r.getErrorMessage());
    }

    // ── Recolha ────────────────────────────────────────────────────────────────────────────────────────────────

    public record CollectRequest(Integer maxPages, Integer maxItems) {}

    @PostMapping("/collect")
    public AtFaqRunResult collect(@RequestBody(required = false) CollectRequest request) {
        AuthenticatedUser user = auth.getRequiredUser();
        return gate.collect(user.organizationId(), user.userId(), request == null ? null : request.maxPages(),
                        request == null ? null : request.maxItems())
                .orElseThrow(() -> new BusinessException(ApiErrorCode.CONFLICT,
                        "Já há uma recolha em curso; a nova não foi iniciada"));
    }

    // ── Conteúdos adquiridos ───────────────────────────────────────────────────────────────────────────────────

    /** Uma versão recolhida de uma FAQ, com proveniência e o estado da Q&A correspondente no circuito comum. */
    public record AcquiredItem(UUID id, String officialFaqId, String subcategory, String question, String answer,
            String sourceUrl, String sourceTitle, OffsetDateTime fetchedAt, OffsetDateTime lastSeenAt,
            String contentHash, String ingestionStatus, boolean current, boolean sourceChanged,
            boolean sourceRemoved, int consecutiveMisses, UUID previousVersionId, String legalReferences,
            String origin, CircuitEntry circuit) {}

    /** Entrada no circuito comum de tratamento e validação. */
    public record CircuitEntry(UUID qaId, String sourceSystem, String externalKey, String question,
            String curationStatus, boolean published, boolean usableInAnswers, OffsetDateTime enteredAt) {}

    @GetMapping("/acquired")
    @Transactional(readOnly = true)
    public List<AcquiredItem> acquired() {
        UUID org = auth.getRequiredUser().organizationId();
        Map<UUID, KnowledgeQuestionAnswer> byId = qas.findByOrganizationIdAndSourceSystemInOrderByCreatedAtAsc(org,
                List.of(atFaq.getSourceSystem())).stream().collect(Collectors.toMap(KnowledgeQuestionAnswer::getId,
                Function.identity()));
        List<AcquiredItem> out = new ArrayList<>();
        for (AtFaqRawItem r : rawItems.findByOrganizationIdOrderByOfficialFaqIdAscFetchedAtAsc(org)) {
            KnowledgeQuestionAnswer qa = r.getImportedQaId() == null ? null : byId.get(r.getImportedQaId());
            out.add(new AcquiredItem(r.getId(), r.getOfficialFaqId(), r.getSubcategory(), r.getQuestionRaw(),
                    r.getAnswerRaw(), r.getSourceUrl(), r.getSourceTitle(), r.getFetchedAt(), r.getLastSeenAt(),
                    r.getContentHash(), r.getIngestionStatus().name(), !r.isSuperseded(), r.isSourceChanged(),
                    r.isSourceRemoved(), r.getConsecutiveMissCount(), r.getPreviousVersionId(),
                    r.getDetectedLegalReferences(), origin(r.getSourceUrl()), qa == null ? null : entry(qa)));
        }
        return out;
    }

    /**
     * Origem de um item, a partir do endereço registado no momento da recolha: {@code SIMULADA} (fonte local: anfitrião
     * de retorno), {@code REAL} (anfitrião da fonte real, {@link #REAL_SOURCE_HOST}) ou {@code DESCONHECIDA} (endereço
     * ausente, inválido ou de outro anfitrião) — nunca se presume real.
     */
    static String origin(String url) {
        String host;
        try {
            host = url == null ? null : URI.create(url).getHost();
        } catch (RuntimeException e) {
            host = null;
        }
        if (host == null) {
            return "DESCONHECIDA";
        }
        host = host.toLowerCase(java.util.Locale.ROOT);
        if (host.equals("127.0.0.1") || host.equals("localhost") || host.equals("[::1]") || host.equals("::1")) {
            return "SIMULADA";
        }
        return REAL_SOURCE_HOST.equals(host) ? "REAL" : "DESCONHECIDA";
    }

    static final String REAL_SOURCE_HOST = "info.portaldasfinancas.gov.pt";

    /** Tudo o que entrou no circuito comum pela recolha ou pela importação em massa. */
    @GetMapping("/circuit")
    @Transactional(readOnly = true)
    public List<CircuitEntry> circuit() {
        UUID org = auth.getRequiredUser().organizationId();
        List<String> sources = new ArrayList<>(properties.importSources());
        sources.add(atFaq.getSourceSystem());
        return qas.findByOrganizationIdAndSourceSystemInOrderByCreatedAtAsc(org, sources).stream()
                .map(CaptureController::entry).toList();
    }

    static CircuitEntry entry(KnowledgeQuestionAnswer qa) {
        boolean usable = qa.getCurationStatus() == KnowledgeCurationStatus.VALIDATED && qa.isPublished();
        return new CircuitEntry(qa.getId(), qa.getSourceSystem(), qa.getExternalKey(), qa.getOriginalQuestion(),
                qa.getCurationStatus().name(), qa.isPublished(), usable, qa.getCreatedAt());
    }

    // ── Agendamento ────────────────────────────────────────────────────────────────────────────────────────────

    @PostMapping("/schedule/suspend")
    public CaptureScheduler.Status suspend() {
        scheduler.suspend();
        return scheduler.status();
    }

    @PostMapping("/schedule/resume")
    public CaptureScheduler.Status resume() {
        scheduler.resume();
        return scheduler.status();
    }

    // ── Fonte simulada (só ensaio) ─────────────────────────────────────────────────────────────────────────────

    /**
     * Muda o estado da fonte simulada local (1 = inicial; 2 = uma FAQ alterada, uma retirada, uma nova). Só existe
     * com a fonte marcada SIMULADO e um endereço de controlo em 127.0.0.1.
     */
    @PostMapping("/simulated-source/state/{state}")
    public Map<String, Object> setSimulatedState(@PathVariable int state) {
        URI base = simulatedControl();
        if (state < 1 || state > 2) {
            throw new BusinessException(ApiErrorCode.VALIDATION_ERROR, "Estado da fonte simulada: 1 ou 2");
        }
        String body = call(HttpRequest.newBuilder(base.resolve("/__estado/" + state))
                .POST(HttpRequest.BodyPublishers.noBody()));
        return Map.of("state", Integer.parseInt(body.trim()));
    }

    private Integer simulatedState() {
        if (properties.sourceMode() != CaptureProperties.SourceMode.SIMULADO
                || blank(properties.simulatedSource().controlUrl())) {
            return null;
        }
        try {
            return Integer.parseInt(call(HttpRequest.newBuilder(simulatedControl().resolve("/__estado")).GET()).trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private URI simulatedControl() {
        if (properties.sourceMode() != CaptureProperties.SourceMode.SIMULADO
                || blank(properties.simulatedSource().controlUrl())) {
            throw new BusinessException(ApiErrorCode.VALIDATION_ERROR, "Sem fonte simulada configurada");
        }
        URI uri = URI.create(properties.simulatedSource().controlUrl());
        if (!"127.0.0.1".equals(uri.getHost()) && !"localhost".equals(uri.getHost())) {
            throw new BusinessException(ApiErrorCode.VALIDATION_ERROR, "A fonte simulada só pode ser local");
        }
        return uri;
    }

    private static String call(HttpRequest.Builder request) {
        try {
            HttpResponse<String> r = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
                    .send(request.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                throw new BusinessException(ApiErrorCode.EXTERNAL_SERVICE_ERROR,
                        "Fonte simulada respondeu " + r.statusCode());
            }
            return r.body();
        } catch (java.io.IOException e) {
            throw new BusinessException(ApiErrorCode.EXTERNAL_SERVICE_ERROR, "Fonte simulada indisponível");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ApiErrorCode.EXTERNAL_SERVICE_ERROR, "Interrompido");
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
