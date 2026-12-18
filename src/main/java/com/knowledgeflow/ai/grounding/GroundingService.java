package com.knowledgeflow.ai.grounding;

import com.knowledgeflow.ai.AIRequest;
import com.knowledgeflow.ai.AIResponse;
import com.knowledgeflow.ai.AIService;
import com.knowledgeflow.ai.grounding.scope.FiscalScopeFilter;
import com.knowledgeflow.ai.grounding.scope.ScopeReason;
import com.knowledgeflow.rag.RagSearchService.RetrievedCase;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class GroundingService {

    private static final Logger log = LoggerFactory.getLogger(GroundingService.class);

    private static final String GROUNDING_CONSTRAINTS = """
            INSTRUÇÕES OBRIGATÓRIAS DO SISTEMA TaxIA:
            1. O contexto documental fornecido abaixo é a única fonte factual autorizada.
            2. Não cites artigos, leis, taxas, prazos, datas ou valores ausentes do contexto.
            3. Não completes lacunas com conhecimento de memória.
            4. Se o contexto não cobrir a pergunta ou parte dela, diz expressamente que essa parte não é
               respondida pela informação validada disponível, sem a completar.
            5. Distingue os factos fornecidos da tua interpretação.
            6. Identifica os elementos em falta quando não consegues responder plenamente.
            7. Comunica expressamente as condições, excepções e limitações de aplicação que constam do
               contexto. Se a pergunta descrever uma situação concreta, não concluas sobre ela: apresenta o
               regime e as condições que teriam de se verificar para que se aplique.
            8. Não afirmes ter consultado fontes externas ao contexto fornecido.
            9. Não inventes fontes, artigos, taxas, prazos ou valores.
            10. Responde directamente ao utilizador: não te refiras ao "contexto", aos "documentos fornecidos",
                à "base de conhecimento" nem ao funcionamento do sistema.
            11. Não acrescentes recomendações de consulta a profissionais nem advertências genéricas; quando
                forem necessárias, são acrescentadas pelo sistema.
            """;

    private final ContextSufficiencyEvaluator evaluator;
    private final AnswerGroundingValidator validator;
    private final SafeResponseFactory safeResponseFactory;
    private final AIService aiService;
    private final GroundingProperties props;
    private final FiscalScopeFilter scopeFilter;
    private final GovernedComposer composer;
    private final CompositionProperties composition;

    public GroundingService(
            ContextSufficiencyEvaluator evaluator,
            AnswerGroundingValidator validator,
            SafeResponseFactory safeResponseFactory,
            AIService aiService,
            GroundingProperties props,
            FiscalScopeFilter scopeFilter) {
        this(evaluator, validator, safeResponseFactory, aiService, props, scopeFilter, null,
                CompositionProperties.legacy());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GroundingService(
            ContextSufficiencyEvaluator evaluator,
            AnswerGroundingValidator validator,
            SafeResponseFactory safeResponseFactory,
            AIService aiService,
            GroundingProperties props,
            FiscalScopeFilter scopeFilter,
            GovernedComposer composer,
            CompositionProperties composition) {
        this.evaluator = evaluator;
        this.validator = validator;
        this.safeResponseFactory = safeResponseFactory;
        this.aiService = aiService;
        this.props = props;
        this.scopeFilter = scopeFilter;
        this.composer = composer;
        this.composition = composition == null ? CompositionProperties.legacy() : composition;
        if (this.composition.governed() && composer == null) {
            throw new IllegalStateException("Composição governada sem compositor");
        }
        log.info("Grounding composition mode: {}", this.composition.governed() ? "governed" : "legacy");
    }

    public GroundedAIResponse process(
            String question,
            String userSystemPrompt,
            List<RetrievedCase> retrievedCases) {
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("compositionMode",
                composition.governed() ? "governed" : "legacy");
        if (composition.governed()) {
            return processGoverned(question, retrievedCases);
        }

        // Só os candidatos relevantes e sem contradição de âmbito (M4-SCOPE) seguem para a
        // avaliação, o prompt, o validador e as fontes.
        List<RetrievedCase> relevanceKept = filterByRelevance(retrievedCases);
        FiscalScopeFilter.FilterOutcome scopeOutcome = scopeFilter.filterDetailed(question, relevanceKept);
        List<RetrievedCase> relevantCases = scopeOutcome.kept();

        ContextSufficiencyAssessment assessment = evaluator.evaluate(relevantCases, question);
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("assessmentStatus", assessment.status().name());
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("relevanceThreshold", props.minimumRelevanceScore());
        log.debug("Context assessment: status={}, fragments={}, sources={}",
                assessment.status(), assessment.fragmentCount(), assessment.distinctSourceCount());

        if (!assessment.isSufficient() && props.skipProviderWhenContextInsufficient()) {
            log.info("Skipping provider: context insufficient (status={})", assessment.status());
            SafeResponseFactory.LimitCause cause = limitCause(relevanceKept, scopeOutcome);
            com.knowledgeflow.ai.transcript.GroundingTrace.fact("limitCause", cause.name());
            return safeResponseFactory.buildRefusal(assessment, cause);
        }

        String controlledPrompt = buildControlledPrompt(userSystemPrompt, relevantCases);
        // I4: o que foi efectivamente enviado ao modelo, com o resumo do conteúdo no momento do envio.
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("sentToModel", relevantCases.stream()
                .map(c -> {
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("sourceQaId", c.sourceQaId() == null ? null : c.sourceQaId().toString());
                    m.put("title", c.title());
                    m.put("similarity", c.similarity());
                    m.put("contentSha256", com.knowledgeflow.ai.transcript.DemoTranscriptRecorder.sha256(
                            c.content() == null ? "" : c.content()));
                    return m;
                })
                .toList());
        AIResponse aiResponse = aiService.complete(new AIRequest(controlledPrompt, question));

        GroundingValidationResult validation = props.enabled()
                ? validator.validate(aiResponse.content(), relevantCases)
                : GroundingValidationResult.noClaimsDetected();

        com.knowledgeflow.ai.transcript.GroundingTrace.fact("validatorClaims", validation.allClaims().size());
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("validatorUnsupported", validation.unsupportedClaims().size());
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("validatorRejected", validation.rejected());
        log.debug("Grounding validation: claims={}, unsupported={}, rejected={}",
                validation.allClaims().size(), validation.unsupportedClaims().size(), validation.rejected());

        if (validation.rejected()) {
            log.warn("Response rejected by grounding validator: {}", validation.rejectionReason());
            return safeResponseFactory.buildRejected(aiResponse, assessment, validation);
        }

        AnswerSupportStatus finalStatus = assessment.status();
        if (!validation.unsupportedClaims().isEmpty()) {
            finalStatus = AnswerSupportStatus.PARTIALLY_SUPPORTED;
        }

        List<AnswerSource> sources = relevantCases.stream()
                .filter(c -> c.content() != null && !c.content().isBlank())
                .collect(Collectors.toMap(
                        RetrievedCase::title,
                        c -> new AnswerSource(c.title(), c.title(), c.similarity(), c.sourceQaId()),
                        (a, b) -> a.relevanceScore() >= b.relevanceScore() ? a : b,
                        LinkedHashMap::new))
                .values().stream()
                .toList();

        // M4B (ADR-007): exactamente os candidatos enviados ao provider no prompt, sem a deduplicação
        // por título das fontes — o risco agregado e a validação humana vêm destes fundamentos.
        List<GroundingFoundation> foundations = relevantCases.stream()
                .map(c -> new GroundingFoundation(c.sourceQaId(), c.title()))
                .toList();

        boolean requiresHuman = assessment.humanReviewRequired()
                || finalStatus == AnswerSupportStatus.PARTIALLY_SUPPORTED;
        String validationMessage = null;
        if (assessment.humanReviewRequired()) {
            validationMessage = "Esta matéria requer validação por profissional fiscal qualificado.";
        } else if (finalStatus == AnswerSupportStatus.PARTIALLY_SUPPORTED) {
            validationMessage = "Algumas afirmações da resposta não puderam ser confirmadas no conhecimento validado.";
        }

        return new GroundedAIResponse(
                aiResponse.content(),
                finalStatus,
                assessment.reason(),
                sources,
                assessment.missingElements(),
                List.of(),
                requiresHuman,
                validationMessage,
                true,
                false,
                null,
                validation.unsupportedClaims().size(),
                aiResponse.provider(),
                aiResponse.modelUsed(),
                aiResponse.inputTokens(),
                aiResponse.outputTokens(),
                aiResponse.durationMillis(),
                foundations);
    }

    /**
     * Motivo da resposta-limite (I3): sem candidatos relevantes é insuficiência de recuperação; com
     * candidatos relevantes todos rejeitados pelo âmbito é inaplicabilidade (exclusão pela pergunta,
     * contexto em falta ou falha técnica primeiro); com candidatos autorizados é insuficiência do
     * conhecimento encontrado.
     */
    static SafeResponseFactory.LimitCause limitCause(List<RetrievedCase> relevanceKept,
            FiscalScopeFilter.FilterOutcome scopeOutcome) {
        if (relevanceKept.isEmpty()) {
            return SafeResponseFactory.LimitCause.RETRIEVAL_INSUFFICIENT;
        }
        if (!scopeOutcome.kept().isEmpty()) {
            return SafeResponseFactory.LimitCause.KNOWLEDGE_INSUFFICIENT;
        }
        var reasons = scopeOutcome.rejectedReasons();
        if (reasons.containsKey(ScopeReason.TECHNICAL_FAILURE)) {
            return SafeResponseFactory.LimitCause.APPLICABILITY_UNCONFIRMED;
        }
        // Um motivo específico só quando todas as rejeições o partilham; motivos diferentes não
        // permitem afirmar nenhum deles sobre todo o conhecimento encontrado.
        boolean onlyExcluded = reasons.keySet().equals(java.util.Set.of(ScopeReason.DOMAIN_EXCLUDED_BY_QUESTION));
        boolean onlyContextMissing = reasons.keySet().equals(java.util.Set.of(ScopeReason.APPLICABILITY_CONTEXT_MISSING));
        if (onlyExcluded) {
            return SafeResponseFactory.LimitCause.EXCLUDED_BY_QUESTION;
        }
        if (onlyContextMissing) {
            return SafeResponseFactory.LimitCause.CONTEXT_MISSING;
        }
        // Só conhecimento de outro imposto (nenhum em comum com a pergunta): não houve apreciação de uma
        // situação, pelo que não se diz que o conhecimento "não se aplica à situação descrita".
        if (reasons.keySet().equals(java.util.Set.of(ScopeReason.DOMAIN_MISMATCH))) {
            return SafeResponseFactory.LimitCause.OTHER_TAX_ONLY;
        }
        if (reasons.containsKey(ScopeReason.DOMAIN_EXCLUDED_BY_QUESTION)
                || reasons.containsKey(ScopeReason.APPLICABILITY_CONTEXT_MISSING)) {
            return SafeResponseFactory.LimitCause.MIXED_INAPPLICABILITY;
        }
        return SafeResponseFactory.LimitCause.NOT_APPLICABLE;
    }

    /**
     * Filtro de relevância candidato a candidato (M4): cada caso recuperado só segue se a sua
     * similaridade for finita e {@code >= minimum-relevance-score}. NaN e infinitos são sempre
     * rejeitados. A ordem do RAG é preservada; o topK e o cálculo da similaridade não mudam.
     */
    private List<RetrievedCase> filterByRelevance(List<RetrievedCase> retrievedCases) {
        return filterByRelevance(retrievedCases, props.minimumRelevanceScore());
    }

    // --- KF-DEMO-PARCEIRO I2: composição governada ---

    private GroundedAIResponse processGoverned(String question, List<RetrievedCase> retrievedCases) {
        double floor = composition.minimumScore() != null ? composition.minimumScore() : props.minimumRelevanceScore();
        List<RetrievedCase> relevanceKept = filterByRelevance(retrievedCases, floor);
        FiscalScopeFilter.FilterOutcome scopeOutcome = scopeFilter.filterDetailed(question, relevanceKept);
        // Só Q&A validadas (com Q&A de origem e conteúdo) podem ser publicadas como unidades.
        List<RetrievedCase> authorised = scopeOutcome.kept().stream()
                .filter(c -> c.sourceQaId() != null && c.content() != null && !c.content().isBlank())
                .toList();

        GroundingProperties floorProps = new GroundingProperties(props.enabled(), props.minimumFragments(),
                props.minimumDistinctSources(), floor, props.rejectUnsupportedSensitiveClaims(),
                props.skipProviderWhenContextInsufficient());
        ContextSufficiencyAssessment assessment = new ContextSufficiencyEvaluator(floorProps).evaluate(authorised, question);
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("assessmentStatus", assessment.status().name());
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("relevanceThreshold", floor);
        if (!assessment.isSufficient() || authorised.isEmpty()) {
            SafeResponseFactory.LimitCause cause = authorised.isEmpty() && !scopeOutcome.kept().isEmpty()
                    ? SafeResponseFactory.LimitCause.KNOWLEDGE_INSUFFICIENT
                    : limitCause(relevanceKept, scopeOutcome);
            com.knowledgeflow.ai.transcript.GroundingTrace.fact("limitCause", cause.name());
            return safeResponseFactory.buildRefusal(assessment, cause);
        }

        com.knowledgeflow.ai.transcript.GroundingTrace.fact("sentToModel", authorised.stream()
                .map(c -> {
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("sourceQaId", c.sourceQaId().toString());
                    m.put("unitVersion", c.unitVersion());
                    m.put("title", c.title());
                    m.put("similarity", c.similarity());
                    m.put("contentSha256", com.knowledgeflow.ai.transcript.DemoTranscriptRecorder.sha256(c.content()));
                    m.put("shortAnswerSha256", com.knowledgeflow.ai.transcript.DemoTranscriptRecorder.sha256(
                            c.shortAnswer() == null ? "" : c.shortAnswer()));
                    return m;
                })
                .toList());

        AIResponse aiResponse;
        try {
            aiResponse = aiService.complete(new AIRequest(GovernedComposer.SYSTEM_PROMPT,
                    GovernedComposer.userPrompt(question, authorised)));
        } catch (RuntimeException e) {
            log.warn("Governed selection unavailable: {}", e.getClass().getSimpleName());
            com.knowledgeflow.ai.transcript.GroundingTrace.fact("limitCause", "SELECTION_FAILED");
            return safeResponseFactory.buildSelectionLimit(assessment, SafeResponseFactory.LimitCause.SELECTION_FAILED, null);
        }

        GovernedComposer.Selection selection = composer.parse(aiResponse.content(), authorised.size(), question);
        com.knowledgeflow.ai.transcript.GroundingTrace.fact("selection", selection);
        if (selection.protocolError() != null) {
            log.warn("Governed selection outside protocol: {}", selection.protocolError());
            com.knowledgeflow.ai.transcript.GroundingTrace.fact("limitCause", "SELECTION_FAILED");
            return safeResponseFactory.buildSelectionLimit(assessment, SafeResponseFactory.LimitCause.SELECTION_FAILED,
                    aiResponse);
        }

        List<RetrievedCase> published = new java.util.ArrayList<>();
        java.util.Map<RetrievedCase, Boolean> divergence = new java.util.HashMap<>();
        int inapplicable = 0;
        int notPertinent = 0;
        for (int i = 0; i < authorised.size(); i++) {
            String id = GovernedComposer.unitId(i);
            GovernedComposer.UnitClassification uc = selection.units().stream()
                    .filter(u -> u.id().equals(id)).findFirst().orElseThrow();
            RetrievedCase c = authorised.get(i);
            com.knowledgeflow.ai.transcript.GroundingTrace.decision(c.sourceQaId(), c.title(), c.similarity(),
                    "selection", uc.classification().name() + (uc.fieldsDiverge() ? ":FIELDS_DIVERGE" : ""));
            if (uc.classification() == GovernedComposer.Classification.PERTINENTE) {
                published.add(c);
                divergence.put(c, uc.fieldsDiverge());
            } else if (uc.classification() == GovernedComposer.Classification.INAPLICAVEL) {
                inapplicable++;
            } else {
                notPertinent++;
            }
        }
        if (published.isEmpty()) {
            // O motivo global só é afirmado quando todas as unidades o confirmam; classificações mistas
            // têm motivo próprio (não se declara inaplicável o que só foi classificado como não pertinente).
            SafeResponseFactory.LimitCause cause = notPertinent == 0
                    ? SafeResponseFactory.LimitCause.NOT_APPLICABLE
                    : inapplicable == 0
                            ? SafeResponseFactory.LimitCause.NOT_RESPONSIVE
                            : SafeResponseFactory.LimitCause.MIXED_SELECTION;
            com.knowledgeflow.ai.transcript.GroundingTrace.fact("limitCause", cause.name());
            return safeResponseFactory.buildSelectionLimit(assessment, cause, aiResponse);
        }

        // Uma lacuna indicada pelo modelo nunca se perde: se não puder ser reproduzida como excerto
        // literal, é assinalada por linha fixa e conta como limitação identificada.
        boolean undisplayedGap = !selection.notCoveredDropped().isEmpty();
        List<String> missing = new java.util.ArrayList<>(selection.notCovered());
        if (undisplayedGap) missing.add(GovernedComposer.undisplayedGapNotice(selection.notCovered()).replace("_", ""));
        String body = GovernedComposer.compose(published, divergence, selection.notCovered(), undisplayedGap,
                selection.concreteSituation());
        // Suporte parcial só quando foi identificada uma parte da pergunta não abrangida (limitação
        // material). Sem essa identificação o estado é SUPPORTED, mas a resposta é marcada como composição
        // literal: a projecção não declara suficiência nem cobertura integral, que não estão demonstradas.
        AnswerSupportStatus status = assessment.status() == AnswerSupportStatus.REQUIRES_HUMAN_REVIEW
                ? AnswerSupportStatus.REQUIRES_HUMAN_REVIEW
                : missing.isEmpty() ? AnswerSupportStatus.SUPPORTED : AnswerSupportStatus.PARTIALLY_SUPPORTED;
        boolean humanReview = assessment.humanReviewRequired();
        // As fontes e os fundamentos são exclusivamente as unidades publicadas.
        List<AnswerSource> sources = published.stream()
                .map(c -> new AnswerSource(c.title(), c.title(), c.similarity(), c.sourceQaId()))
                .toList();
        List<GroundingFoundation> foundations = published.stream()
                .map(c -> new GroundingFoundation(c.sourceQaId(), c.title()))
                .toList();
        return new GroundedAIResponse(
                body,
                status,
                "Composição governada: %d unidade(s) validada(s) publicada(s) de %d autorizada(s)."
                        .formatted(published.size(), authorised.size()),
                sources,
                List.copyOf(missing),
                List.of(),
                humanReview,
                humanReview ? SafeResponseFactory.HIGH_RISK_MESSAGE : null,
                true,
                false,
                null,
                0,
                aiResponse.provider(),
                aiResponse.modelUsed(),
                aiResponse.inputTokens(),
                aiResponse.outputTokens(),
                aiResponse.durationMillis(),
                foundations,
                true);
    }

    private List<RetrievedCase> filterByRelevance(List<RetrievedCase> retrievedCases, double threshold) {
        if (retrievedCases == null || retrievedCases.isEmpty()) {
            return List.of();
        }
        List<RetrievedCase> kept = retrievedCases.stream()
                .filter(c -> Double.isFinite(c.similarity()) && c.similarity() >= threshold)
                .toList();
        for (RetrievedCase c : retrievedCases) {
            com.knowledgeflow.ai.transcript.GroundingTrace.decision(c.sourceQaId(), c.title(), c.similarity(), "relevance",
                    kept.contains(c) ? "KEPT" : "BELOW_THRESHOLD");
        }
        log.info("Relevance filter: retrieved={}, kept={}, discarded={}, threshold={}, topScore={}",
                retrievedCases.size(), kept.size(), retrievedCases.size() - kept.size(), threshold,
                retrievedCases.get(0).similarity());
        return kept;
    }

    private String buildControlledPrompt(String userSystemPrompt, List<RetrievedCase> cases) {
        StringBuilder sb = new StringBuilder();
        sb.append(GROUNDING_CONSTRAINTS);

        if (userSystemPrompt != null && !userSystemPrompt.isBlank()) {
            sb.append("\n").append(userSystemPrompt);
        }

        if (!cases.isEmpty()) {
            sb.append("\n\n---\nCONTEXTO DOCUMENTAL AUTORIZADO:\n");
            for (RetrievedCase c : cases) {
                sb.append("\n[FONTE: ").append(c.title()).append("]\n");
                sb.append("Pergunta: ").append(c.question()).append("\n");
                if (c.content() != null) {
                    sb.append("Resposta validada: ").append(c.content()).append("\n");
                }
            }
            sb.append("---\nResponde exclusivamente com base nos documentos acima.");
        }

        return sb.toString();
    }
}
