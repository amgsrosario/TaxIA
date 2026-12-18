package com.knowledgeflow.ai.transcript;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgeflow.ai.documented.AnswerProjection;
import com.knowledgeflow.ai.grounding.AnswerSupportStatus;
import com.knowledgeflow.ai.grounding.GroundedAIResponse;
import com.knowledgeflow.ai.grounding.GroundingFoundation;
import com.knowledgeflow.common.web.CorrelationIdFilter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** KF-DEMO-PARCEIRO I4: registo local das perguntas e respostas. */
class DemoTranscriptRecorderTest {

    @TempDir
    Path tmp;

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @AfterEach
    void clear() {
        MDC.clear();
        GroundingTrace.end();
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordsQuestionPresentedAnswerDecisionsUnitsAndConsumption() throws Exception {
        Path file = tmp.resolve("registo/transcricao.jsonl");
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID qa = UUID.randomUUID();
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(Map.of("sourceQaId", qa.toString(), "version", 11)));
        var recorder = new DemoTranscriptRecorder(true, file.toString(), jdbc, mapper);
        MDC.put(CorrelationIdFilter.MDC_KEY, "cid-123");

        recorder.begin();
        GroundingTrace.decision(qa, "Unidade AIMI", 0.91, "relevance", "KEPT");
        GroundingTrace.decision(qa, "Unidade AIMI", 0.91, "scope", "ALLOWED:NO_CONTRADICTION");
        GroundingTrace.fact("validatorClaims", 0);
        var grounded = new GroundedAIResponse("Resposta do modelo.", AnswerSupportStatus.SUPPORTED, "OK",
                List.of(), List.of(), List.of(), false, null, true, false, null, 0,
                "anthropic", "claude-haiku-4-5", 573, 260, 1200L, List.of(new GroundingFoundation(qa, "Unidade AIMI")));
        var projection = new AnswerProjection(null, null, "Resposta apresentada.", List.of(), List.of("aviso"),
                List.of("limitação"), null, List.of(), List.of());

        recorder.record("/demo/ask", "Pergunta sobre o AIMI?", grounded, projection, null);

        List<String> lines = Files.readAllLines(file);
        assertThat(lines).hasSize(1);
        JsonNode line = mapper.readTree(lines.get(0));
        assertThat(line.get("correlationId").asText()).isEqualTo("cid-123");
        assertThat(line.get("outcome").asText()).isEqualTo("COMPLETED");
        assertThat(line.get("question").asText()).isEqualTo("Pergunta sobre o AIMI?");
        assertThat(line.at("/presented/projection/visibleAnswer").asText()).isEqualTo("Resposta apresentada.");
        assertThat(line.at("/presented/projection/visibleWarnings/0").asText()).isEqualTo("aviso");
        assertThat(line.at("/decisions/1/outcome").asText()).isEqualTo("ALLOWED:NO_CONTRADICTION");
        assertThat(line.at("/facts/validatorClaims").asInt()).isZero();
        assertThat(line.at("/units/0/version").asInt()).isEqualTo(11);
        assertThat(line.at("/grounding/modelAnswer").asText()).isEqualTo("Resposta do modelo.");
        assertThat(line.at("/grounding/inputTokens").asInt()).isEqualTo(573);
        assertThat(line.at("/grounding/outputTokens").asInt()).isEqualTo(260);
        assertThat(line.at("/grounding/model").asText()).isEqualTo("claude-haiku-4-5");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent()))).isEqualTo("rwx------");
    }

    @Test
    void appendsOneLinePerRequestAndRecordsFailures() throws Exception {
        Path file = tmp.resolve("t.jsonl");
        var recorder = new DemoTranscriptRecorder(true, file.toString(), mock(JdbcTemplate.class), mapper);

        recorder.begin();
        recorder.recordFailure("/demo/ask", "Pergunta 1", new IllegalStateException("x"));
        recorder.begin();
        recorder.recordFailure("/demo/ask", "Pergunta 2", new IllegalArgumentException("y"));

        List<String> lines = Files.readAllLines(file);
        assertThat(lines).hasSize(2);
        assertThat(mapper.readTree(lines.get(1)).get("error").asText()).isEqualTo(IllegalArgumentException.class.getName());
        assertThat(mapper.readTree(lines.get(0)).get("outcome").asText()).isEqualTo("FAILED");
    }

    @Test
    void disabledByDefaultWritesNothingAndKeepsNoTrace() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        var recorder = new DemoTranscriptRecorder(false, tmp.resolve("x.jsonl").toString(), jdbc, mapper);

        recorder.begin();
        GroundingTrace.decision(null, "t", 0.9, "relevance", "KEPT");
        recorder.recordFailure("/demo/ask", "q", new IllegalStateException());

        assertThat(recorder.enabled()).isFalse();
        assertThat(Files.exists(tmp.resolve("x.jsonl"))).isFalse();
        assertThat(GroundingTrace.end()).isNull();
        verifyNoInteractions(jdbc);
    }

    @Test
    void enabledWithoutPathStaysDisabled() {
        assertThat(new DemoTranscriptRecorder(true, " ", null, mapper).enabled()).isFalse();
    }
}
