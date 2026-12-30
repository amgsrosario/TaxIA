package com.knowledgeflow.ai.conversation;

import com.knowledgeflow.ai.documented.AnswerProjection;
import com.knowledgeflow.ai.documented.AnswerProjectionService;
import com.knowledgeflow.ai.documented.CuratedSourceResolver;
import com.knowledgeflow.ai.documented.DocumentedTaxiaAnswer;
import com.knowledgeflow.ai.documented.DocumentedTaxiaAnswerMapper;
import com.knowledgeflow.ai.documented.FoundationGovernance;
import com.knowledgeflow.ai.documented.FoundationGovernanceResolver;
import com.knowledgeflow.ai.documented.VisibilityLevelResolver;
import com.knowledgeflow.ai.grounding.GroundedAIResponse;
import com.knowledgeflow.ai.grounding.GroundingService;
import com.knowledgeflow.ai.transcript.DemoTranscriptRecorder;
import com.knowledgeflow.common.error.ApiErrorCode;
import com.knowledgeflow.common.error.BusinessException;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import com.knowledgeflow.security.AuthenticatedUserContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M1 — conversa governada (experimental). Cada vez passa pelo {@link ConversationService}; quando há unidade pertinente
 * e aplicável, a resposta é a do percurso governado existente (o mesmo do {@code /demo/ask}: recuperação, filtro de
 * âmbito com os factos da conversa, composição, verificação e projecção com a lente DEMO).
 */
@RestController
@RequestMapping("/api/v1/admin/ai/conversations")
@PreAuthorize("hasRole('ADMIN')")
public class ConversationController {

    private final ConversationService conversations;
    private final GroundingService grounding;
    private final AuthenticatedUserContext auth;
    private final DocumentedTaxiaAnswerMapper mapper;
    private final AnswerProjectionService projection;
    private final VisibilityLevelResolver visibility;
    private final CuratedSourceResolver sources;
    private final FoundationGovernanceResolver governance;
    private final DemoTranscriptRecorder transcript;
    private final ConversationFocus focus;

    public ConversationController(ConversationService conversations, GroundingService grounding,
            AuthenticatedUserContext auth, DocumentedTaxiaAnswerMapper mapper, AnswerProjectionService projection,
            VisibilityLevelResolver visibility, CuratedSourceResolver sources, FoundationGovernanceResolver governance,
            DemoTranscriptRecorder transcript, ConversationFocus focus) {
        this.conversations = conversations;
        this.grounding = grounding;
        this.auth = auth;
        this.mapper = mapper;
        this.projection = projection;
        this.visibility = visibility;
        this.sources = sources;
        this.governance = governance;
        this.transcript = transcript;
        this.focus = focus;
    }

    public record TurnRequest(@NotBlank @Size(max = 4000) String message) {}

    @PostMapping
    public ConversationService.ConversationView start() {
        return conversations.start(auth.getRequiredUser().organizationId());
    }

    @GetMapping("/{id}")
    public ConversationService.ConversationView get(@PathVariable UUID id) {
        return conversations.get(auth.getRequiredUser().organizationId(), id).orElseThrow(ConversationController::notFound);
    }

    @PostMapping("/{id}/turns")
    public ConversationService.Turn turn(@PathVariable UUID id, @Valid @RequestBody TurnRequest request) {
        UUID org = auth.getRequiredUser().organizationId();
        return conversations.turn(org, id, request.message(),
                (ConversationService.ConversationalPipeline) (question, retrieved, topic, memory)
                        -> answer(org, id, question, retrieved, topic, memory))
                .orElseThrow(ConversationController::notFound);
    }

    /**
     * Percurso governado (selecção, verificação, projecção) e, quando há unidades publicadas, a resposta orientada à
     * pergunta da vez ({@link ConversationFocus}). O texto integral validado segue sempre no payload; sem resposta
     * orientada utilizável, a vez mostra-o como até aqui.
     */
    private ConversationService.AnswerResult answer(UUID org, UUID conversationId, String question,
            List<RetrievedCase> retrieved, List<ConversationFocus.UserMessage> topic,
            Map<String, ConversationFocus.Remembered> memory) {
        transcript.begin();
        try {
            com.knowledgeflow.ai.transcript.GroundingTrace.fact("conversationId", conversationId.toString());
            com.knowledgeflow.ai.transcript.GroundingTrace.fact("conversationTopic", topic);
            GroundedAIResponse g = grounding.process(question, null, retrieved);
            FoundationGovernance gov = governance.resolve(org, g.foundations());
            DocumentedTaxiaAnswer doc = mapper.fromGroundedResponse(question, g, sources.resolve(g.sources()), gov);
            AnswerProjection p = projection.project(doc, visibility.resolveForDemo());
            boolean limit = g.responseRejected() || g.supportStatus() == null
                    || g.supportStatus() == com.knowledgeflow.ai.grounding.AnswerSupportStatus.INSUFFICIENT_CONTEXT
                    || g.supportStatus() == com.knowledgeflow.ai.grounding.AnswerSupportStatus.REJECTED_UNSUPPORTED;
            String reply = p.visibleAnswer();
            boolean focused = false;
            if (!limit && g.foundations() != null && !g.foundations().isEmpty()) {
                List<RetrievedCase> published = new java.util.ArrayList<>();
                for (var f : g.foundations()) {
                    retrieved.stream().filter(r -> f.sourceQaId() != null && f.sourceQaId().equals(r.sourceQaId()))
                            .findFirst().filter(r -> !published.contains(r)).ifPresent(published::add);
                }
                var fo = focus.focus(published, topic, memory);
                if (fo.isPresent()) {
                    reply = fo.get().reply();
                    focused = true;
                    com.knowledgeflow.ai.transcript.GroundingTrace.fact("focus", Map.of(
                            "answerSentences", fo.get().answerSentenceIds(),
                            "conditions", fo.get().conditions().stream().map(c -> Map.of(
                                    "sentence", c.condition().sentence().text(), "state", c.state().name(),
                                    "userExcerpt", c.userExcerpt() == null ? "" : c.userExcerpt())).toList(),
                            "notCovered", fo.get().notCovered()));
                }
            }
            transcript.record("/conversations", question, g, p, focused ? reply : null);
            return new ConversationService.AnswerResult(reply, limit,
                    Map.of("projectedAnswer", p, "providerCalled", g.providerCalled(), "focused", focused));
        } catch (RuntimeException e) {
            transcript.recordFailure("/conversations", question, e);
            throw e;
        }
    }

    private static BusinessException notFound() {
        return new BusinessException(ApiErrorCode.NOT_FOUND, "Conversa inexistente ou expirada");
    }
}
