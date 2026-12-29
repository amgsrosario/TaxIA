package com.knowledgeflow.rag;

import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import com.knowledgeflow.rag.RagSearchService.SourceKind;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * M1 — recuperação híbrida (experimental, desligada por omissão). Junta aos candidatos da pesquisa semântica os das
 * unidades Q&amp;A validadas e publicadas que coincidem lexicalmente com a pergunta (texto completo do PostgreSQL,
 * configuração {@code portuguese}, termos em disjunção), e ordena a união por fusão de posições (RRF).
 * <p>
 * <b>Não altera a admissão.</b> Cada candidato traz a sua própria semelhança vectorial, calculada na mesma consulta; o
 * limiar de relevância, o filtro de âmbito e a composição governada decidem como antes. A medição de 29/12/2026 mostrou
 * que admitir unidades abaixo do limiar por coincidência lexical admitiria uma unidade errada numa pergunta sem
 * resposta; por isso essa regra não existe. O ganho é o conjunto de candidatos: uma unidade lexicalmente exacta que a
 * pesquisa semântica deixou fora do topK passa a ser avaliada.
 * <p>
 * Só Q&amp;A (os casos não entram neste ramo); as mesmas condições de validade, publicação e organização do ramo
 * semântico.
 */
@Component
public class HybridRetrieval {

    private static final Logger log = LoggerFactory.getLogger(HybridRetrieval.class);
    static final int RRF_K = 60;

    static final String LEXICAL = """
            WITH q AS (
                SELECT to_tsquery('portuguese', NULLIF(replace(plainto_tsquery('portuguese', ?)::text, '&', '|'), ''))
                       AS query)
            SELECT COALESCE(kqa.normalized_question, kqa.original_question) AS title,
                   kqa.original_question   AS question,
                   COALESCE(kqa.technical_answer, kqa.short_answer)         AS content,
                   1 - (kqae.embedding <=> ?::vector)                       AS similarity,
                   kqa.id::text   AS source_qa_id,
                   kqa.short_answer AS short_answer,
                   kqa.version    AS unit_version,
                   ts_rank_cd(to_tsvector('portuguese', COALESCE(kqa.normalized_question, '') || ' '
                              || kqa.original_question || ' ' || COALESCE(kqa.short_answer, '')), q.query, 32) AS lexical
            FROM knowledge_qa_embeddings kqae
            JOIN knowledge_question_answers kqa ON kqa.id = kqae.knowledge_qa_id
            CROSS JOIN q
            WHERE q.query IS NOT NULL
              AND kqa.organization_id = ?
              AND kqa.curation_status = 'VALIDATED'
              AND kqa.published_at IS NOT NULL
              AND kqa.technical_answer IS NOT NULL
              AND (kqa.valid_to IS NULL OR kqa.valid_to >= CURRENT_DATE)
              AND (kqa.valid_from IS NULL OR kqa.valid_from <= CURRENT_DATE)
              AND to_tsvector('portuguese', COALESCE(kqa.normalized_question, '') || ' ' || kqa.original_question
                              || ' ' || COALESCE(kqa.short_answer, '')) @@ q.query
            ORDER BY lexical DESC
            LIMIT ?
            """;

    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final int lexicalK;

    public HybridRetrieval(JdbcTemplate jdbc,
            @Value("${knowledgeflow.rag.hybrid.enabled:false}") boolean enabled,
            @Value("${knowledgeflow.rag.hybrid.lexical-k:5}") int lexicalK) {
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.lexicalK = lexicalK > 0 ? lexicalK : 5;
    }

    public boolean enabled() {
        return enabled;
    }

    /** União dos candidatos semânticos com os lexicais, ordenada por RRF; sem alterar nenhuma semelhança. */
    public List<RetrievedCase> augment(UUID organizationId, String question, String vectorLiteral,
            List<RetrievedCase> semantic) {
        if (!enabled || question == null || question.isBlank()) {
            return semantic;
        }
        List<RetrievedCase> lexical;
        try {
            lexical = jdbc.query(LEXICAL, (rs, n) -> new RetrievedCase(
                    rs.getString("title"), rs.getString("question"), rs.getString("content"),
                    rs.getDouble("similarity"), SourceKind.KNOWLEDGE_QA, UUID.fromString(rs.getString("source_qa_id")),
                    rs.getString("short_answer"), (Integer) rs.getObject("unit_version")),
                    question, vectorLiteral, organizationId, lexicalK);
        } catch (RuntimeException e) {
            // Falha do ramo lexical nunca impede a consulta: fica a pesquisa semântica.
            log.warn("Recuperação híbrida: ramo lexical indisponível ({}); só pesquisa semântica",
                    e.getClass().getSimpleName());
            return semantic;
        }
        return fuse(semantic, lexical);
    }

    static List<RetrievedCase> fuse(List<RetrievedCase> semantic, List<RetrievedCase> lexical) {
        Map<Object, RetrievedCase> byKey = new LinkedHashMap<>();
        Map<Object, Double> score = new HashMap<>();
        for (int i = 0; i < semantic.size(); i++) {
            RetrievedCase c = semantic.get(i);
            Object k = key(c);
            byKey.putIfAbsent(k, c);
            score.merge(k, 1.0 / (RRF_K + i + 1), Double::sum);
        }
        for (int i = 0; i < lexical.size(); i++) {
            RetrievedCase c = lexical.get(i);
            Object k = key(c);
            byKey.putIfAbsent(k, c);
            score.merge(k, 1.0 / (RRF_K + i + 1), Double::sum);
        }
        List<Object> keys = new ArrayList<>(byKey.keySet());
        keys.sort(Comparator.comparingDouble((Object k) -> score.get(k)).reversed());
        List<RetrievedCase> out = new ArrayList<>(keys.size());
        keys.forEach(k -> out.add(byKey.get(k)));
        int added = out.size() - semantic.size();
        if (added > 0) {
            log.info("Recuperação híbrida: {} candidato(s) lexical(is) fora do topK semântico", added);
        }
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("hybridLexicalAdded", added);
        return out;
    }

    private static Object key(RetrievedCase c) {
        return c.sourceQaId() != null ? c.sourceQaId() : c.sourceKind() + ":" + c.title();
    }
}
