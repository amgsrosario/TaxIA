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

    public ConversationController(ConversationService conversations, GroundingService grounding,
            AuthenticatedUserContext auth, DocumentedTaxiaAnswerMapper mapper, AnswerProjectionService projection,
            VisibilityLevelResolver visibility, CuratedSourceResolver sources, FoundationGovernanceResolver governance,
            DemoTranscriptRecorder transcript) {
        this.conversations = conversations;
        this.grounding = grounding;
        this.auth = auth;
        this.mapper = mapper;
        this.projection = projection;
        this.visibility = visibility;
        this.sources = sources;
        this.governance = governance;
        this.transcript = transcript;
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
        return conversations.turn(org, id, request.message(), (question, retrieved) -> answer(org, question, retrieved))
                .orElseThrow(ConversationController::notFound);
    }

    private ConversationService.AnswerResult answer(UUID org, String question, List<RetrievedCase> retrieved) {
        transcript.begin();
        try {
            GroundedAIResponse g = grounding.process(question, null, retrieved);
            FoundationGovernance gov = governance.resolve(org, g.foundations());
            DocumentedTaxiaAnswer doc = mapper.fromGroundedResponse(question, g, sources.resolve(g.sources()), gov);
            AnswerProjection p = projection.project(doc, visibility.resolveForDemo());
            transcript.record("/conversations", question, g, p, null);
            boolean limit = g.responseRejected() || g.supportStatus() == null
                    || g.supportStatus() == com.knowledgeflow.ai.grounding.AnswerSupportStatus.INSUFFICIENT_CONTEXT
                    || g.supportStatus() == com.knowledgeflow.ai.grounding.AnswerSupportStatus.REJECTED_UNSUPPORTED;
            return new ConversationService.AnswerResult(p.visibleAnswer(), limit,
                    Map.of("projectedAnswer", p, "providerCalled", g.providerCalled()));
        } catch (RuntimeException e) {
            transcript.recordFailure("/conversations", question, e);
            throw e;
        }
    }

    private static BusinessException notFound() {
        return new BusinessException(ApiErrorCode.NOT_FOUND, "Conversa inexistente ou expirada");
    }
}
