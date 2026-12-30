package com.knowledgeflow.ai.grounding;

import com.knowledgeflow.ai.AIResponse;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Respostas-limite (KF-DEMO-PARCEIRO I3). O texto distingue o motivo — insuficiência de recuperação,
 * inaplicabilidade, insuficiência do conhecimento encontrado e impossibilidade de fundamentação — sem
 * referências ao funcionamento interno e sem declarar inexistente um conhecimento cuja recuperação ou
 * aplicabilidade não foi estabelecida. A recomendação de validação profissional só aparece quando é
 * materialmente justificada (matéria de risco elevado); a necessidade de parecer continua a ser decidida
 * e apresentada à parte (ADR-007).
 */
@Component
public class SafeResponseFactory {

    /** Motivo de uma resposta-limite sem chamada ao modelo. */
    public enum LimitCause {
        /** Nenhum conhecimento validado recuperado com relevância suficiente: não prova que não exista. */
        RETRIEVAL_INSUFFICIENT,
        /** Conhecimento encontrado, mas de imposto que a pergunta exclui expressamente (I1). */
        EXCLUDED_BY_QUESTION,
        /** Conhecimento encontrado, mas inaplicável à situação descrita (âmbito ou exclusão declarada). */
        NOT_APPLICABLE,
        /** Só foi encontrado conhecimento validado de outro imposto (nenhum em comum com a pergunta). */
        OTHER_TAX_ONLY,
        /** Conhecimento encontrado que só se aplica com condições que a pergunta não indica. */
        CONTEXT_MISSING,
        /** Conhecimento encontrado rejeitado por motivos diferentes (por exemplo, um excluído e outro sem contexto). */
        MIXED_INAPPLICABILITY,
        /** Não foi possível confirmar a aplicabilidade do conhecimento encontrado (falha técnica). */
        APPLICABILITY_UNCONFIRMED,
        /** Conhecimento encontrado e aplicável, mas insuficiente para responder com fundamento. */
        KNOWLEDGE_INSUFFICIENT,
        /** I2: a classificação não encontrou, no conhecimento autorizado, nada que responda à pergunta. */
        NOT_RESPONSIVE,
        /** I2: parte do conhecimento encontrado não responde à pergunta e parte não se aplica à situação descrita. */
        MIXED_SELECTION,
        /** I2: a classificação falhou ou ficou fora do protocolo. */
        SELECTION_FAILED
    }

    static final String RETRIEVAL_INSUFFICIENT_ANSWER =
            "Não foi encontrado conhecimento validado que corresponda a esta pergunta. Isto não significa que "
            + "a matéria não esteja tratada: reformular a pergunta, com outros termos ou com os elementos "
            + "essenciais da situação, pode permitir identificá-lo.";

    static final String EXCLUDED_BY_QUESTION_ANSWER =
            "O conhecimento validado encontrado respeita a um imposto que a pergunta exclui expressamente, "
            + "pelo que não é usado para lhe responder.";

    static final String NOT_APPLICABLE_ANSWER =
            "O conhecimento validado encontrado não se aplica à situação descrita na pergunta, pelo que não é "
            + "usado para lhe responder.";

    static final String OTHER_TAX_ONLY_ANSWER =
            "O conhecimento validado encontrado respeita a outro imposto que não o da pergunta, pelo que não é "
            + "usado para lhe responder. Isto não significa que a matéria não esteja tratada.";

    static final String CONTEXT_MISSING_ANSWER =
            "O conhecimento validado encontrado só se aplica verificadas condições que a pergunta não indica. "
            + "Descrever os elementos essenciais da situação pode permitir uma resposta fundamentada.";

    static final String MIXED_INAPPLICABILITY_ANSWER =
            "O conhecimento validado encontrado não é usado para responder: não se aplica à pergunta tal como "
            + "está formulada ou depende de elementos que ela não indica. Descrever a situação com mais "
            + "pormenor pode permitir uma resposta fundamentada.";

    static final String APPLICABILITY_UNCONFIRMED_ANSWER =
            "Não foi possível confirmar se o conhecimento validado encontrado se aplica a esta pergunta; por "
            + "segurança, não é apresentada resposta.";

    static final String KNOWLEDGE_INSUFFICIENT_ANSWER =
            "O conhecimento validado encontrado não é suficiente para responder com fundamento a esta pergunta.";

    static final String NOT_RESPONSIVE_ANSWER =
            "O conhecimento validado encontrado não responde a esta pergunta.";

    static final String MIXED_SELECTION_ANSWER =
            "O conhecimento validado encontrado não é usado para responder: parte dele não responde a esta "
            + "pergunta e parte não se aplica à situação nela descrita.";

    static final String SELECTION_FAILED_ANSWER =
            "Não foi possível identificar, no conhecimento validado encontrado, o que responde a esta pergunta; "
            + "por segurança, não é apresentada resposta.";

    static final String REJECTED_ANSWER =
            "A resposta preparada continha afirmações (taxas, artigos, prazos ou valores) que não foi possível "
            + "confirmar no conhecimento validado; por segurança, não é apresentada.";

    static final String REJECTED_REVIEW_MESSAGE =
            "Sem resposta fundamentada, a questão requer apreciação por profissional fiscal qualificado.";

    static final String HIGH_RISK_MESSAGE =
            "Esta matéria envolve risco elevado e requer validação por profissional fiscal qualificado.";

    /** Compatibilidade: sem motivo conhecido, conta como insuficiência de recuperação (nunca declara inexistência). */
    public GroundedAIResponse buildRefusal(ContextSufficiencyAssessment assessment) {
        return buildRefusal(assessment, LimitCause.RETRIEVAL_INSUFFICIENT);
    }

    public GroundedAIResponse buildRefusal(ContextSufficiencyAssessment assessment, LimitCause cause) {
        boolean humanReview = assessment.humanReviewRequired();
        return new GroundedAIResponse(
                answerFor(cause),
                AnswerSupportStatus.INSUFFICIENT_CONTEXT,
                assessment.reason(),
                List.of(),
                assessment.missingElements(),
                List.of(),
                humanReview,
                humanReview ? HIGH_RISK_MESSAGE : null,
                false,
                false,
                null,
                0,
                "none",
                "none",
                0,
                0,
                0L,
                List.of());
    }

    static String answerFor(LimitCause cause) {
        return switch (cause == null ? LimitCause.RETRIEVAL_INSUFFICIENT : cause) {
            case RETRIEVAL_INSUFFICIENT -> RETRIEVAL_INSUFFICIENT_ANSWER;
            case EXCLUDED_BY_QUESTION -> EXCLUDED_BY_QUESTION_ANSWER;
            case NOT_APPLICABLE -> NOT_APPLICABLE_ANSWER;
            case OTHER_TAX_ONLY -> OTHER_TAX_ONLY_ANSWER;
            case CONTEXT_MISSING -> CONTEXT_MISSING_ANSWER;
            case MIXED_INAPPLICABILITY -> MIXED_INAPPLICABILITY_ANSWER;
            case APPLICABILITY_UNCONFIRMED -> APPLICABILITY_UNCONFIRMED_ANSWER;
            case KNOWLEDGE_INSUFFICIENT -> KNOWLEDGE_INSUFFICIENT_ANSWER;
            case NOT_RESPONSIVE -> NOT_RESPONSIVE_ANSWER;
            case MIXED_SELECTION -> MIXED_SELECTION_ANSWER;
            case SELECTION_FAILED -> SELECTION_FAILED_ANSWER;
        };
    }

    /**
     * I2: resposta-limite depois da classificação pelo modelo (sem unidade pertinente, inaplicável ou fora do
     * protocolo). Regista o consumo da chamada, quando houve; nenhum texto do modelo é publicado.
     */
    public GroundedAIResponse buildSelectionLimit(ContextSufficiencyAssessment assessment, LimitCause cause,
            AIResponse aiResponse) {
        boolean humanReview = assessment.humanReviewRequired();
        return new GroundedAIResponse(
                answerFor(cause),
                AnswerSupportStatus.INSUFFICIENT_CONTEXT,
                assessment.reason(),
                List.of(),
                assessment.missingElements(),
                List.of(),
                humanReview,
                humanReview ? HIGH_RISK_MESSAGE : null,
                aiResponse != null,
                false,
                null,
                0,
                aiResponse != null ? aiResponse.provider() : "none",
                aiResponse != null ? aiResponse.modelUsed() : "none",
                aiResponse != null ? aiResponse.inputTokens() : 0,
                aiResponse != null ? aiResponse.outputTokens() : 0,
                aiResponse != null ? aiResponse.durationMillis() : 0L,
                List.of());
    }

    public GroundedAIResponse buildRejected(
            AIResponse aiResponse,
            ContextSufficiencyAssessment assessment,
            GroundingValidationResult validation) {
        // Uma resposta bloqueada exige sempre revisão humana (regra mantida); a mensagem é dita uma só vez
        // e sem referência ao funcionamento interno.
        return new GroundedAIResponse(
                REJECTED_ANSWER,
                AnswerSupportStatus.REJECTED_UNSUPPORTED,
                validation.rejectionReason(),
                List.of(),
                assessment.missingElements(),
                List.of(),
                true,
                assessment.humanReviewRequired() ? HIGH_RISK_MESSAGE : REJECTED_REVIEW_MESSAGE,
                true,
                true,
                validation.rejectionReason(),
                validation.unsupportedClaims().size(),
                aiResponse.provider(),
                aiResponse.modelUsed(),
                aiResponse.inputTokens(),
                aiResponse.outputTokens(),
                aiResponse.durationMillis(),
                List.of());
    }
}
