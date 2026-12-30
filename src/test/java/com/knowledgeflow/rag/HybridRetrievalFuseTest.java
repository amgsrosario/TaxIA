package com.knowledgeflow.rag;

import static org.assertj.core.api.Assertions.assertThat;

import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import com.knowledgeflow.rag.RagSearchService.SourceKind;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HybridRetrievalFuseTest {

    static RetrievedCase doc(String title, double sim) {
        return new RetrievedCase(title, "q", "c", sim);
    }

    static RetrievedCase qa(UUID id, double sim) {
        return new RetrievedCase("t", "q", "c", sim, SourceKind.KNOWLEDGE_QA, id, "s", 1);
    }

    @Test
    void documentosComOMesmoTituloNuncaSaoFundidos() {
        List<RetrievedCase> semantic = List.of(doc("Mesmo título", 0.9), doc("Mesmo título", 0.89));
        assertThat(HybridRetrieval.fuse(semantic, List.of())).hasSize(2);
    }

    @Test
    void ordemSemanticaPreservadaELexicaisAcrescentadosUmaSoVez() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        List<RetrievedCase> semantic = List.of(qa(a, 0.95), doc("d", 0.9), qa(b, 0.88));
        List<RetrievedCase> lexical = List.of(qa(b, 0.88), qa(c, 0.86), qa(c, 0.86));
        List<RetrievedCase> out = HybridRetrieval.fuse(semantic, lexical);
        assertThat(out).hasSize(4);
        assertThat(out.subList(0, 3)).containsExactlyElementsOf(semantic);
        assertThat(out.get(3).sourceQaId()).isEqualTo(c);
    }
}
