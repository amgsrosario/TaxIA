import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { ApiError, conversationApi, type ConversationTurn, type ConversationView } from "../api/client";
import { DocumentedAnswerPanel } from "../components/DocumentedAnswerPanel";
import { MarkdownText } from "../components/MarkdownText";
import type { AnswerProjection } from "../api/types";

/**
 * M1 — conversa governada (experimental). Mostra, em cada vez, o desfecho (resposta, pergunta complementar,
 * inaplicabilidade, insuficiência de conhecimento), os factos esclarecidos e a decisão sobre cada unidade validada
 * recuperada. A recuperação de uma unidade não basta para a usar: só é mobilizada se for aplicável aos factos.
 */

const OUTCOME: Record<ConversationTurn["outcome"], string> = {
  ANSWER: "Resposta com conhecimento validado aplicável",
  ANSWER_LIMITED: "Conhecimento validado aplicável, mas sem resposta verificada (resposta-limite)",
  FACTS_INSUFFICIENT: "Falta um facto: pergunta complementar",
  NOT_APPLICABLE: "Conhecimento encontrado, mas não aplicável aos factos",
  KNOWLEDGE_INSUFFICIENT: "Sem conhecimento validado suficiente",
};
const FACT: Record<string, string> = {
  DECLARED: "declarado na pergunta",
  ESTABLISHED: "confirmado em resposta",
  DENIED: "negado",
  CONTRADICTED: "contraditado (volta a ser perguntado)",
};

/** A conversa sobrevive a uma nova autenticação no mesmo separador (o servidor guarda-a durante 2 h sem uso). */
const STORAGE_KEY = "kf-m1-conversa";

const PARECER: Record<string, string> = {
  NONE: "Parecer profissional não indicado",
  SUGGESTED: "Parecer profissional recomendado",
  REQUIRED: "Parecer profissional necessário",
};

function indications(p: AnswerProjection | undefined): string {
  if (!p) return "";
  return JSON.stringify([p.visibleWarnings ?? [], p.visibleLimitations ?? [], p.visibleParecerRequirement ?? ""]);
}

/** Limitações, avisos e indicação de parecer da vez, uma vez cada (sem repetir frases iguais). */
function Indications({ p }: { p: AnswerProjection }) {
  const items = [...new Set([...(p.visibleWarnings ?? []), ...(p.visibleLimitations ?? [])])];
  return (
    <ul>
      {items.map((w) => <li key={w}>{w}</li>)}
      {p.visibleParecerRequirement && <li>{PARECER[p.visibleParecerRequirement] ?? p.visibleParecerRequirement}</li>}
    </ul>
  );
}

export function ConversationPage() {
  const [conv, setConv] = useState<ConversationView | null>(null);
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function startNew() {
    setError(null);
    try {
      const c = await conversationApi.start();
      sessionStorage.setItem(STORAGE_KEY, c.id);
      setConv(c);
    } catch (e) {
      setError(e instanceof ApiError ? e.message : "Erro inesperado.");
    }
  }

  useEffect(() => {
    const saved = sessionStorage.getItem(STORAGE_KEY);
    if (!saved) {
      void startNew();
      return;
    }
    conversationApi.get(saved).then(setConv).catch(() => void startNew());
  }, []);

  async function send(text: string) {
    if (!conv || busy || text.trim() === "") return;
    setBusy(true);
    setError(null);
    try {
      await conversationApi.turn(conv.id, text.trim());
      setConv(await conversationApi.get(conv.id));
      setMessage("");
    } catch (e) {
      setError(e instanceof ApiError ? e.message : "Erro inesperado.");
    } finally {
      setBusy(false);
    }
  }

  function onSubmit(e: FormEvent) {
    e.preventDefault();
    void send(message);
  }

  return (
    <div className="page">
      <h1>Conversa governada (M1, experimental)</h1>
      <p className="muted">
        Os factos considerados são só os do vocabulário de aplicabilidade validado. Nenhuma condição nova é introduzida.
      </p>
      {error && <div className="banner error">{error}</div>}
      {conv?.turns.map((t, i) => {
        const p = t.answer?.projectedAnswer;
        const answered = (t.outcome === "ANSWER" || t.outcome === "ANSWER_LIMITED") && p;
        // Vez anterior com resposta: se as indicações forem as mesmas, mostra-se uma linha que remete para ela.
        const prev = conv.turns.slice(0, i).reverse().find((x) => x.answer?.projectedAnswer);
        const same = answered && prev && indications(prev.answer?.projectedAnswer) === indications(p);
        return (
        <div key={t.number} className="card" style={{ marginBottom: "1rem" }}>
          <p><strong>Vez {t.number}:</strong> {t.message}</p>
          {t.followUp && (
            <p className="muted">
              Continuação do mesmo caso — pergunta considerada: «{t.effectiveQuestion}». Se for outro caso, use
              «Nova conversa» ou indique-o («outro caso», «outra pessoa»).
            </p>
          )}
          <div className={t.outcome === "ANSWER" ? "banner success" : t.outcome === "FACTS_INSUFFICIENT" ? "banner info" : "banner warning"}>
            <strong>{OUTCOME[t.outcome]}</strong>
            {t.outcome !== "ANSWER" && t.outcome !== "ANSWER_LIMITED" && <><br />{t.reply}</>}
          </div>
          {answered && t.answer?.focused && (
            <>
              <MarkdownText text={t.reply} className="value doc-answer-body" />
              {/* Limitações e parecer sempre visíveis em cada resposta (C7); se forem as da vez anterior, diz-se. */}
              <section>
                <strong>Limitações e parecer</strong>
                {same && <span className="muted"> (as mesmas da vez {prev!.number})</span>}
                <Indications p={p} />
              </section>
              <details>
                <summary>Texto integral validado, fontes e indicações completas</summary>
                <DocumentedAnswerPanel projection={p} />
              </details>
            </>
          )}
          {answered && !t.answer?.focused && <DocumentedAnswerPanel projection={p} />}
          {t.complementaryQuestion && conv.pending?.marker === t.complementaryQuestion.marker && t.number === conv.turns.length && (
            <p>
              <button disabled={busy} onClick={() => void send("Sim")}>Sim</button>{" "}
              <button disabled={busy} onClick={() => void send("Não")}>Não</button>
            </p>
          )}
          {t.units.length > 0 && (
            <details>
              <summary>Unidades validadas recuperadas e decisão ({t.units.length})</summary>
              <ul>
                {t.units.map((u) => (
                  <li key={u.unitId}>
                    {u.title} — semelhança {u.similarity.toFixed(2)} — {u.decision}
                    {u.missingFacts.length > 0 && ` — facto exigido por esclarecer: ${u.missingFacts.join(", ")}`}
                  </li>
                ))}
              </ul>
            </details>
          )}
        </div>
        );
      })}
      <form onSubmit={onSubmit}>
        <textarea rows={3} maxLength={4000} value={message} onChange={(e) => setMessage(e.target.value)}
          placeholder={conv?.turns.length ? "Continue a conversa…" : "Faça uma pergunta…"} style={{ width: "100%" }} />
        <button type="submit" disabled={busy || !conv}>Enviar</button>{" "}
        <button type="button" disabled={busy} onClick={() => void startNew()}>Nova conversa</button>
      </form>
      {conv && conv.facts.length > 0 && (
        <section>
          <h2>Factos da conversa</h2>
          <ul>
            {conv.facts.map((f) => (
              <li key={f.marker}>{f.label}: {FACT[f.state]} (vez {f.turn})</li>
            ))}
          </ul>
        </section>
      )}
    </div>
  );
}
