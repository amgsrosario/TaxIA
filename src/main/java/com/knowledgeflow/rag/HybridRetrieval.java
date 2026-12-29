package com.knowledgeflow.rag;

import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import com.knowledgeflow.rag.RagSearchService.SourceKind;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * M1 — recuperação híbrida (experimental, desligada por omissão). Acrescenta aos candidatos da pesquisa semântica,
 * <b>depois deles e sem os reordenar</b>, as unidades Q&amp;A validadas e publicadas que coincidem lexicalmente com a
 * pergunta (texto completo do PostgreSQL, configuração {@code portuguese}, termos em disjunção) e que a pesquisa
 * semântica deixou fora do topK; entre si, por grau lexical e depois por identificador (ordem estável).
 * <p>
 * <b>O critério de admissão não muda; o conjunto de candidatos sim.</b> Cada candidato acrescentado traz a sua própria
 * semelhança vectorial, calculada na mesma consulta; o limiar de relevância, o filtro de âmbito e a composição governada
 * decidem como antes. Um acrescentado que passe o limiar e o filtro pode, por isso, ser admitido — é esse o ganho
 * pretendido. A ordem dos candidatos semânticos nunca muda, pelo que a unidade examinada primeiro (p. ex. para uma
 * pergunta complementar) também não. A medição de 29/12/2026 mostrou que admitir unidades abaixo do limiar por
 * coincidência lexical admitiria uma unidade errada numa pergunta sem resposta; por isso essa regra não existe.
 * <p>
 * O ramo lexical corre numa ligação própria, fora de qualquer transacção do chamador: uma falha dele nunca afecta a
 * consulta nem a transacção envolvente; fica a pesquisa semântica.
 * <p>
 * Só Q&amp;A (os casos não entram neste ramo); as mesmas condições de validade, publicação e organização do ramo
 * semântico.
 */
@Component
public class HybridRetrieval {

    private static final Logger log = LoggerFactory.getLogger(HybridRetrieval.class);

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
            ORDER BY lexical DESC, kqa.id
            LIMIT ?
            """;

    private final javax.sql.DataSource dataSource;
    private final boolean enabled;
    private final int lexicalK;

    public HybridRetrieval(javax.sql.DataSource dataSource,
            @Value("${knowledgeflow.rag.hybrid.enabled:false}") boolean enabled,
            @Value("${knowledgeflow.rag.hybrid.lexical-k:5}") int lexicalK) {
        this.dataSource = dataSource;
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
        List<RetrievedCase> lexical = new ArrayList<>();
        // Ligação própria (não a da transacção do chamador): um erro aqui não deixa nenhuma transacção abortada.
        try (java.sql.Connection con = dataSource.getConnection();
                java.sql.PreparedStatement ps = con.prepareStatement(LEXICAL)) {
            con.setReadOnly(true);
            ps.setString(1, question);
            ps.setString(2, vectorLiteral);
            ps.setObject(3, organizationId);
            ps.setInt(4, lexicalK);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    lexical.add(new RetrievedCase(rs.getString("title"), rs.getString("question"),
                            rs.getString("content"), rs.getDouble("similarity"), SourceKind.KNOWLEDGE_QA,
                            UUID.fromString(rs.getString("source_qa_id")), rs.getString("short_answer"),
                            (Integer) rs.getObject("unit_version")));
                }
            }
        } catch (java.sql.SQLException | RuntimeException e) {
            log.warn("Recuperação híbrida: ramo lexical indisponível ({}); só pesquisa semântica",
                    e.getClass().getSimpleName());
            return semantic;
        }
        return fuse(semantic, lexical);
    }

    /**
     * Semânticos primeiro, na ordem recebida e todos mantidos (os documentos, sem Q&amp;A de origem, nunca são fundidos);
     * depois os lexicais cuja Q&amp;A ainda não estava, na ordem lexical, cada uma uma só vez.
     */
    static List<RetrievedCase> fuse(List<RetrievedCase> semantic, List<RetrievedCase> lexical) {
        List<RetrievedCase> out = new ArrayList<>(semantic);
        java.util.Set<UUID> seen = new java.util.HashSet<>();
        for (RetrievedCase c : semantic) {
            if (c.sourceQaId() != null) {
                seen.add(c.sourceQaId());
            }
        }
        int added = 0;
        for (RetrievedCase c : lexical) {
            if (c.sourceQaId() != null && seen.add(c.sourceQaId())) {
                out.add(c);
                added++;
            }
        }
        if (added > 0) {
            log.info("Recuperação híbrida: {} candidato(s) lexical(is) fora do topK semântico", added);
        }
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("hybridLexicalAdded", added);
        return out;
    }
}
