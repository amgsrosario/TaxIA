package com.knowledgeflow.ai.transcript;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.knowledgeflow.ai.documented.AnswerProjection;
import com.knowledgeflow.ai.grounding.GroundedAIResponse;
import com.knowledgeflow.ai.grounding.GroundingFoundation;
import com.knowledgeflow.common.web.CorrelationIdFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Registo das perguntas e respostas do ambiente de demonstração (KF-DEMO-PARCEIRO I4).
 * <p>
 * Uma linha JSON por pedido, escrita de forma síncrona antes da devolução da resposta, num ficheiro só
 * legível pelo utilizador do processo (directório 700, ficheiro 600). Cada linha contém: o identificador
 * de correlação, a pergunta, a resposta efectivamente apresentada (a projecção completa e, no
 * {@code /ask}, o texto devolvido), as decisões de relevância e de âmbito por candidato, as unidades
 * usadas com versão, data de actualização e resumo SHA-256 do conteúdo, a resposta do modelo, o estado
 * do validador e o consumo (fornecedor, modelo, tokens, duração).
 * <p>
 * Nunca regista cabeçalhos, credenciais, tokens de sessão nem configuração; o que o utilizador escrever
 * com a forma de uma chave de API, de um token JWT ou de um cabeçalho Bearer é ocultado antes da escrita.
 * Desligado por omissão ({@code knowledgeflow.demo.transcript.enabled=false}); recusa ligar-se com o perfil
 * {@code prod} activo, e só o lançador do ambiente isolado de demonstração o liga.
 * <p>
 * Protecção: em cada escrita, o directório e o ficheiro não podem ser ligações simbólicas e as permissões
 * são repostas em 700/600. Preservação: a escrita falhada é <b>fail-closed</b> — o pedido termina em erro
 * e a resposta não é apresentada sem registo.
 * <p>
 * Rastreabilidade: o resumo SHA-256 do conteúdo enviado ao modelo é tirado no momento do envio
 * ({@code facts.sentToModel}); a versão e os resumos lidos no fim do pedido são comparados com ele
 * ({@code contentMatchesSent}), para detectar uma alteração concorrente.
 */
@Component
public class DemoTranscriptRecorder {

    private static final Logger log = LoggerFactory.getLogger(DemoTranscriptRecorder.class);

    private final boolean enabled;
    private final Path file;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper mapper;

    /** Formas de segredo ocultadas antes da escrita. */
    private static final java.util.regex.Pattern SECRET = java.util.regex.Pattern.compile(
            "sk-ant-[A-Za-z0-9_\\-]{8,}|\\bsk-[A-Za-z0-9]{20,}|(?i:bearer)\\s+[A-Za-z0-9._\\-]{16,}"
                    + "|eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}");

    /** A escrita do registo falhou: o pedido não é respondido sem registo (fail-closed). */
    public static class TranscriptWriteException extends RuntimeException {
        public TranscriptWriteException(String message) {
            super(message);
        }
    }

    public DemoTranscriptRecorder(
            @Value("${knowledgeflow.demo.transcript.enabled:false}") boolean enabled,
            @Value("${knowledgeflow.demo.transcript.path:}") String path,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper) {
        this(enabled, path, jdbcTemplate, objectMapper, new String[0]);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DemoTranscriptRecorder(
            @Value("${knowledgeflow.demo.transcript.enabled:false}") boolean enabled,
            @Value("${knowledgeflow.demo.transcript.path:}") String path,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            org.springframework.core.env.Environment environment) {
        this(enabled, path, jdbcTemplate, objectMapper, environment.getActiveProfiles());
    }

    DemoTranscriptRecorder(boolean enabled, String path, JdbcTemplate jdbcTemplate, ObjectMapper objectMapper,
            String[] activeProfiles) {
        boolean prod = java.util.Arrays.stream(activeProfiles).anyMatch(p -> p.equalsIgnoreCase("prod"));
        if (enabled && prod) {
            log.error("Registo de demonstração recusado: perfil prod activo");
        }
        enabled = enabled && !prod;
        this.enabled = enabled && path != null && !path.isBlank();
        this.file = this.enabled ? Path.of(path) : null;
        this.jdbcTemplate = jdbcTemplate;
        this.mapper = objectMapper.copy().disable(SerializationFeature.INDENT_OUTPUT);
        if (enabled && !this.enabled) {
            log.warn("Registo de demonstração pedido sem caminho (knowledgeflow.demo.transcript.path): desligado");
        }
        if (this.enabled) {
            log.info("Registo de demonstração ligado");
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /** Início do pedido: abre o rasto das decisões. */
    public void begin() {
        if (enabled) {
            GroundingTrace.begin();
        }
    }

    /** Pedido concluído. */
    public void record(String endpoint, String question, GroundedAIResponse grounded, AnswerProjection projection,
            String returnedAnswer) {
        if (!enabled) {
            return;
        }
        GroundingTrace trace = GroundingTrace.end();
        Map<String, Object> line = header(endpoint, question, "COMPLETED");
        line.put("presented", presented(projection, returnedAnswer));
        line.put("decisions", trace == null ? List.of() : trace.decisions());
        line.put("facts", trace == null ? Map.of() : trace.facts());
        line.put("units", units(grounded, trace));
        line.put("grounding", grounding(grounded));
        write(line);
    }

    /** Pedido interrompido por erro: fica registada a pergunta e a classe do erro. */
    public void recordFailure(String endpoint, String question, RuntimeException error) {
        if (!enabled) {
            return;
        }
        GroundingTrace trace = GroundingTrace.end();
        Map<String, Object> line = header(endpoint, question, "FAILED");
        line.put("error", error.getClass().getName());
        line.put("decisions", trace == null ? List.of() : trace.decisions());
        line.put("facts", trace == null ? Map.of() : trace.facts());
        write(line);
    }

    private Map<String, Object> header(String endpoint, String question, String outcome) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("recordedAt", Instant.now().toString());
        line.put("correlationId", MDC.get(CorrelationIdFilter.MDC_KEY));
        line.put("endpoint", endpoint);
        line.put("outcome", outcome);
        line.put("question", question);
        return line;
    }

    private static Map<String, Object> presented(AnswerProjection projection, String returnedAnswer) {
        Map<String, Object> presented = new LinkedHashMap<>();
        presented.put("projection", projection);
        if (returnedAnswer != null) {
            presented.put("answer", returnedAnswer);
        }
        return presented;
    }

    private static Map<String, Object> grounding(GroundedAIResponse g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("supportStatus", g.supportStatus() == null ? null : g.supportStatus().name());
        m.put("supportReason", g.supportReason());
        m.put("providerCalled", g.providerCalled());
        m.put("responseRejected", g.responseRejected());
        m.put("rejectionReason", g.rejectionReason());
        m.put("unsupportedClaimsCount", g.unsupportedClaimsCount());
        m.put("requiresHumanValidation", g.requiresHumanValidation());
        m.put("validationMessage", g.validationMessage());
        m.put("missingInformation", g.missingInformation());
        m.put("limitations", g.limitations());
        m.put("modelAnswer", g.answer());
        m.put("sources", g.sources());
        m.put("provider", g.provider());
        m.put("model", g.model());
        m.put("inputTokens", g.inputTokens());
        m.put("outputTokens", g.outputTokens());
        m.put("durationMillis", g.durationMillis());
        return m;
    }

    /** Unidades recuperadas ou usadas, com versão e resumo do conteúdo enviado ao modelo. */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> units(GroundedAIResponse g, GroundingTrace trace) {
        Map<String, String> sentSha = new java.util.HashMap<>();
        Object sent = trace == null ? null : trace.facts().get("sentToModel");
        if (sent instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m && m.get("sourceQaId") != null) {
                    sentSha.put(String.valueOf(m.get("sourceQaId")), String.valueOf(m.get("contentSha256")));
                }
            }
        }
        Set<UUID> ids = new LinkedHashSet<>();
        if (g.foundations() != null) {
            g.foundations().stream().map(GroundingFoundation::sourceQaId).filter(Objects::nonNull).forEach(ids::add);
        }
        if (trace != null) {
            trace.decisions().stream().map(GroundingTrace.CandidateDecision::sourceQaId).filter(Objects::nonNull)
                    .forEach(ids::add);
        }
        List<Map<String, Object>> units = new ArrayList<>();
        Set<UUID> used = new LinkedHashSet<>();
        if (g.foundations() != null) {
            g.foundations().stream().map(GroundingFoundation::sourceQaId).filter(Objects::nonNull).forEach(used::add);
        }
        for (UUID id : ids) {
            try {
                units.addAll(jdbcTemplate.query("""
                        SELECT id, version, curation_status, published_at, updated_at,
                               COALESCE(technical_answer, '') AS technical_answer,
                               COALESCE(short_answer, '') AS short_answer
                        FROM knowledge_question_answers WHERE id = ?
                        """, (rs, n) -> {
                    Map<String, Object> u = new LinkedHashMap<>();
                    u.put("sourceQaId", rs.getString("id"));
                    u.put("usedAsFoundation", used.contains(id));
                    u.put("version", rs.getInt("version"));
                    u.put("curationStatus", rs.getString("curation_status"));
                    u.put("publishedAt", String.valueOf(rs.getTimestamp("published_at")));
                    u.put("updatedAt", String.valueOf(rs.getTimestamp("updated_at")));
                    String technical = sha256(rs.getString("technical_answer"));
                    u.put("technicalAnswerSha256", technical);
                    u.put("shortAnswerSha256", sha256(rs.getString("short_answer")));
                    String sentHash = sentSha.get(id.toString());
                    u.put("sentToModel", sentHash != null);
                    if (sentHash != null) {
                        // O conteúdo enviado é a resposta técnica (a recuperação exige-a).
                        u.put("contentMatchesSent", sentHash.equals(technical));
                    }
                    return u;
                }, id));
            } catch (RuntimeException e) {
                units.add(Map.of("sourceQaId", id.toString(), "unitStateUnavailable", true,
                        "error", e.getClass().getSimpleName(), "sentToModel", sentSha.containsKey(id.toString())));
            }
        }
        return units;
    }

    private synchronized void write(Map<String, Object> line) {
        Object cid = line.get("correlationId");
        try {
            String original = mapper.writeValueAsString(line);
            String redacted = redact(original);
            if (!redacted.equals(original)) {
                // Preservação verificável sem guardar o segredo: o resumo da linha original permite
                // confirmar, contra o texto apresentado, que só as formas de segredo foram ocultadas.
                Map<String, Object> marked = new LinkedHashMap<>(line);
                marked.put("redacted", true);
                marked.put("originalLineSha256", sha256(original));
                redacted = redact(mapper.writeValueAsString(marked));
            }
            String json = redacted + "\n";
            Path dir = file.toAbsolutePath().normalize().getParent();
            if (dir != null && Files.exists(dir) && !dir.toRealPath().equals(dir)) {
                throw new IOException("o caminho do registo contém ligações simbólicas");
            }
            if (dir != null && Files.notExists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
            if (dir != null && Files.isSymbolicLink(dir)) {
                throw new IOException("directório do registo é uma ligação simbólica");
            }
            if (Files.isSymbolicLink(file)) {
                throw new IOException("ficheiro do registo é uma ligação simbólica");
            }
            if (Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            }
            if (dir != null) {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            }
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            Files.writeString(file, json, StandardCharsets.UTF_8, StandardOpenOption.APPEND, StandardOpenOption.SYNC,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | RuntimeException e) {
            log.error("Registo de demonstração: falha de escrita (correlationId={}, erro={})", cid, e.getClass().getSimpleName());
            throw new TranscriptWriteException("Registo de demonstração indisponível: resposta não apresentada sem registo");
        }
    }

    static String redact(String text) {
        return SECRET.matcher(text).replaceAll("[OCULTADO]");
    }

    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
