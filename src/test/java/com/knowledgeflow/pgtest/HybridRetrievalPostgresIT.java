package com.knowledgeflow.pgtest;

import static org.assertj.core.api.Assertions.assertThat;

import com.knowledgeflow.common.observability.KnowledgeFlowMetrics;
import com.knowledgeflow.rag.EmbeddingProperties;
import com.knowledgeflow.rag.EmbeddingService;
import com.knowledgeflow.rag.HybridRetrieval;
import com.knowledgeflow.rag.RagSearchService;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import com.knowledgeflow.rag.ValidatedCasesPolicy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * M1 — recuperação híbrida sobre PostgreSQL real: uma unidade lexicalmente exacta fora do topK semântico entra nos
 * candidatos, com a sua própria semelhança (a admissão não muda); só unidades validadas, publicadas e da organização.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HybridRetrievalPostgresIT {

    @Container
    static final PostgreSQLContainer<?> pg = PgContainers.pgvector().withDatabaseName("hibrida");

    static final UUID ORG = UUID.randomUUID();
    static final UUID OTHER = UUID.randomUUID();
    JdbcTemplate jdbc;
    UUID lexicalUnit;
    UUID aboveFloorUnit;

    @BeforeAll
    void seed() {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(ds);
        OffsetDateTime now = OffsetDateTime.now();
        for (UUID o : List.of(ORG, OTHER)) {
            jdbc.update("INSERT INTO organizations(id, name, created_at, updated_at) VALUES (?, ?, ?, ?)", o,
                    "Org " + o, now, now);
        }
        // Seis unidades semanticamente muito próximas da pergunta, sem os termos dela.
        for (int i = 0; i < 6; i++) {
            qa(ORG, "Pergunta genérica número " + i + " sobre procedimentos", true, true, 0.05f * i);
        }
        // Unidade com os termos e semelhança acima do limiar, mas fora do topK=5: o ganho pretendido.
        aboveFloorUnit = qa(ORG, "Prazo da opção pela tributação conjunta dos casados", true, true, 0.5f);
        // Unidade com os termos da pergunta, semanticamente afastada (fica fora do topK=5).
        lexicalUnit = qa(ORG, "Prazo da declaração de opção pela tributação conjunta no adicional ao IMI", true, true, 9f);
        // Mesmos termos, mas não publicada, ou de outra organização: nunca aparecem.
        qa(ORG, "Prazo da declaração de opção pela tributação conjunta (rascunho)", false, false, 9f);
        qa(OTHER, "Prazo da declaração de opção pela tributação conjunta noutra organização", true, true, 9f);
    }

    private UUID qa(UUID org, String question, boolean validated, boolean published, float far) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        jdbc.update("INSERT INTO knowledge_question_answers(id, organization_id, original_question, original_answer, "
                + "technical_answer, short_answer, curation_status, published_at, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'r', 'resposta técnica', 'síntese', ?, ?, ?, ?)", id, org, question,
                validated ? "VALIDATED" : "IMPORTED", published ? now : null, now, now);
        jdbc.update("INSERT INTO knowledge_qa_embeddings(knowledge_qa_id, embedding) VALUES (?, ?::vector)", id,
                vector(far).toString());
        return id;
    }

    private List<RetrievedCase> search(boolean hybridOn) {
        EmbeddingService embedding = new EmbeddingService() {
            @Override public List<Float> embedQuery(String text) { return vector(0f); }
            @Override public List<Float> embedPassage(String text) { return vector(0f); }
        };
        RagSearchService rag = new RagSearchService(embedding, jdbc,
                new EmbeddingProperties(null, 5, null, null, null, null, null),
                new KnowledgeFlowMetrics(new SimpleMeterRegistry()), new ValidatedCasesPolicy(false, jdbc.getDataSource()));
        rag.setHybridRetrieval(new HybridRetrieval(jdbc.getDataSource(), hybridOn, 5));
        return rag.findSimilar(ORG, "Qual é o prazo da opção pela tributação conjunta?");
    }

    @Test
    void semHibridaAUnidadeLexicalFicaDeFora() {
        assertThat(search(false)).hasSize(5).extracting(RetrievedCase::sourceQaId)
                .doesNotContain(lexicalUnit, aboveFloorUnit);
    }

    @Test
    void comHibridaEntraNosCandidatosComASuaPropriaSemelhanca() {
        List<RetrievedCase> results = search(true);
        assertThat(results).hasSize(7).extracting(RetrievedCase::sourceQaId).contains(lexicalUnit, aboveFloorUnit)
                .doesNotHaveDuplicates();
        // A ordem semântica não muda: os cinco primeiros são os do topK semântico, pela mesma ordem.
        assertThat(results.subList(0, 5)).containsExactlyElementsOf(search(false));
        // O acrescentado acima do limiar fica com a sua semelhança real (≈0,894 ≥ 0,85): pode ser admitido.
        RetrievedCase above = results.stream().filter(r -> aboveFloorUnit.equals(r.sourceQaId())).findFirst().orElseThrow();
        assertThat(above.similarity()).isGreaterThan(0.85);
        RetrievedCase lex = results.stream().filter(r -> lexicalUnit.equals(r.sourceQaId())).findFirst().orElseThrow();
        // A semelhança não é inflacionada: continua a ser a vectorial (baixa), e o limiar decide como antes.
        double expected = jdbc.queryForObject("SELECT 1 - (embedding <=> ?::vector) FROM knowledge_qa_embeddings "
                + "WHERE knowledge_qa_id = ?", Double.class, vector(0f).toString(), lexicalUnit);
        assertThat(lex.similarity()).isEqualTo(expected).isLessThan(0.5);
        assertThat(lex.shortAnswer()).isEqualTo("síntese");
        assertThat(lex.unitVersion()).isNotNull();
    }

    @Test
    void perguntaSemTermosUteisNaoAlteraOsResultados() {
        RagSearchService rag = new RagSearchService(new EmbeddingService() {
            @Override public List<Float> embedQuery(String text) { return vector(0f); }
            @Override public List<Float> embedPassage(String text) { return vector(0f); }
        }, jdbc, new EmbeddingProperties(null, 5, null, null, null, null, null),
                new KnowledgeFlowMetrics(new SimpleMeterRegistry()), new ValidatedCasesPolicy(false, jdbc.getDataSource()));
        rag.setHybridRetrieval(new HybridRetrieval(jdbc.getDataSource(), true, 5));
        assertThat(rag.findSimilar(ORG, "e o?")).hasSize(5);
    }

    static List<Float> vector(float second) {
        List<Float> v = new java.util.ArrayList<>(Collections.nCopies(768, 0f));
        v.set(0, 1f);
        v.set(1, second);
        return v;
    }
}
