import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { ApiError, conversationApi, type ConversationTurn, type ConversationView } from "../api/client";
import { DocumentedAnswerPanel } from "../components/DocumentedAnswerPanel";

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

export function ConversationPage() {
  const [conv, setConv] = useState<ConversationView | null>(null);
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function startNew() {
    setError(null);
    try {
      setConv(await conversationApi.start());
    } catch (e) {
      setError(e instanceof ApiError ? e.message : "Erro inesperado.");
    }
  }

  useEffect(() => {
    void startNew();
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
      {conv?.turns.map((t) => (
        <div key={t.number} className="card" style={{ marginBottom: "1rem" }}>
          <p><strong>Vez {t.number}:</strong> {t.message}</p>
          {t.followUp && <p className="muted">Seguimento — pergunta considerada: «{t.effectiveQuestion}»</p>}
          <div className={t.outcome === "ANSWER" ? "banner success" : t.outcome === "FACTS_INSUFFICIENT" ? "banner info" : "banner warning"}>
            <strong>{OUTCOME[t.outcome]}</strong>
            {t.outcome !== "ANSWER" && t.outcome !== "ANSWER_LIMITED" && <><br />{t.reply}</>}
          </div>
          {(t.outcome === "ANSWER" || t.outcome === "ANSWER_LIMITED") && t.answer?.projectedAnswer && <DocumentedAnswerPanel projection={t.answer.projectedAnswer} />}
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
      ))}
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
