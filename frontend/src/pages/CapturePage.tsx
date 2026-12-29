import { Fragment, useCallback, useEffect, useMemo, useState } from "react";
import { Link } from "react-router-dom";
import {
  ApiError,
  captureApi,
  importQaJson,
  type CaptureAcquiredItem,
  type CaptureCircuitEntry,
  type CaptureOverview,
  type QaImportReport,
} from "../api/client";

/**
 * KF-CAP-01 — aplicação experimental de captação de conhecimento.
 * Recolha (circuito das FAQ), importação em massa (JSON), conteúdos adquiridos com proveniência, entrada no circuito
 * comum de tratamento e validação, e agendamento. Nada é promovido: só o conhecimento validado e publicado pela
 * curadoria pode fundamentar respostas.
 */

const STATUS_LABEL: Record<string, string> = {
  IMPORTED: "nova (importada para o circuito)",
  CHANGED_AT_SOURCE: "alterada na fonte",
  POSSIBLY_REMOVED: "potencialmente retirada",
  READY_FOR_IMPORT: "pronta a importar",
  NEEDS_REVIEW: "precisa de revisão",
  FAILED: "falhou",
};

function fmt(d: string | null | undefined): string {
  return d ? new Date(d).toLocaleString("pt-PT") : "—";
}

function errorText(e: unknown): string {
  return e instanceof ApiError ? e.message : "Erro inesperado.";
}

export function CapturePage() {
  const [overview, setOverview] = useState<CaptureOverview | null>(null);
  const [acquired, setAcquired] = useState<CaptureAcquiredItem[]>([]);
  const [circuit, setCircuit] = useState<CaptureCircuitEntry[]>([]);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [importFile, setImportFile] = useState<File | null>(null);
  const [importReport, setImportReport] = useState<QaImportReport | null>(null);
  const [showHistory, setShowHistory] = useState(false);
  const [open, setOpen] = useState<string | null>(null);

  const reload = useCallback(async () => {
    try {
      const [o, a, c] = await Promise.all([captureApi.overview(), captureApi.acquired(), captureApi.circuit()]);
      setOverview(o);
      setAcquired(a);
      setCircuit(c);
    } catch (e) {
      setError(errorText(e));
    }
  }, []);

  useEffect(() => {
    void reload();
  }, [reload]);

  async function run(label: string, action: () => Promise<string>) {
    setBusy(true);
    setError(null);
    setMessage(null);
    try {
      setMessage(`${label}: ${await action()}`);
    } catch (e) {
      setError(`${label}: ${errorText(e)}`);
    } finally {
      setBusy(false);
      await reload();
    }
  }

  const collect = () =>
    run("Recolha", async () => {
      const r = await captureApi.collect();
      const rep = r.report;
      return `${r.status} — novas ${rep.newItems ?? 0}, alteradas ${rep.changedItems ?? 0}, sem alteração ${
        rep.unchangedItems ?? 0
      }, possivelmente retiradas ${(rep.possiblyRemoved as number | undefined) ?? 0}`;
    });

  const doImport = (dryRun: boolean) =>
    run(dryRun ? "Importação (ensaio, sem escrita)" : "Importação", async () => {
      if (!importFile) throw new ApiError(400, "NO_FILE", "Escolha um ficheiro JSON.");
      const source = overview?.importSources[0] ?? "kf-cap-01-importacao";
      const rep = await importQaJson(importFile, source, dryRun);
      setImportReport(rep);
      return `linhas ${rep.totalRows}: criadas ${rep.imported}, actualizadas ${rep.updated}, duplicados ${rep.duplicated}, inválidas ${rep.invalid}, ignoradas ${rep.skipped}`;
    });

  const visible = useMemo(
    () => (showHistory ? acquired : acquired.filter((i) => i.current)),
    [acquired, showHistory],
  );
  const counts = useMemo(() => {
    const cur = acquired.filter((i) => i.current);
    return {
      current: cur.length,
      versions: acquired.length,
      changed: cur.filter((i) => i.ingestionStatus === "CHANGED_AT_SOURCE").length,
      removed: cur.filter((i) => i.ingestionStatus === "POSSIBLY_REMOVED").length,
      usable: circuit.filter((c) => c.usableInAnswers).length,
    };
  }, [acquired, circuit]);

  if (!overview) return <p>{error ?? "A carregar…"}</p>;
  const simulated = overview.sourceMode === "SIMULADO";

  return (
    <div className="page">
      <h1>Captação de conhecimento (KF-CAP-01, experimental)</h1>

      <div className={simulated ? "banner warning" : "banner info"} role="status">
        <strong>Fonte: {overview.sourceMode}</strong> — {overview.sourceLabel}
        <br />
        Endereço: <code>{overview.sourceBaseUrl}</code> · anfitriões autorizados: {overview.allowedHosts.join(", ")}
        {!overview.collectionEnabled && <><br />A recolha está desligada nesta instalação.</>}
        {!overview.collectionAllowedHere && <><br />A recolha da fonte real só corre na organização dedicada à recolha real.</>}
      </div>
      <p className="muted">
        Tudo o que é adquirido entra no circuito comum de curadoria como conhecimento <em>não validado</em>. Nenhum
        conteúdo adquirido fundamenta respostas antes de ser validado e publicado. Adquiridos utilizáveis em respostas:{" "}
        <strong>{counts.usable}</strong>.
      </p>

      {message && <div className="banner success">{message}</div>}
      {error && <div className="banner error">{error}</div>}

      <section>
        <h2>1. Recolha</h2>
        <button disabled={busy || !overview.collectionEnabled || !overview.collectionAllowedHere} onClick={collect}>
          Executar recolha
        </button>{" "}
        {simulated && overview.simulatedSourceState !== null && (
          <>
            <span className="muted">Estado da fonte simulada: {overview.simulatedSourceState}</span>{" "}
            <button
              disabled={busy}
              onClick={() =>
                run("Fonte simulada", async () => `estado ${(await captureApi.setSimulatedState(1)).state} (inicial)`)
              }
            >
              Estado 1 (inicial)
            </button>{" "}
            <button
              disabled={busy}
              onClick={() =>
                run(
                  "Fonte simulada",
                  async () =>
                    `estado ${(await captureApi.setSimulatedState(2)).state} (FAQ 4001 alterada, 4003 retirada, 4005 nova)`,
                )
              }
            >
              Estado 2 (alterações)
            </button>
          </>
        )}
        <p className="muted">
          Repetir a recolha sem alterações na fonte não cria duplicados. Uma FAQ ausente só é marcada «potencialmente
          retirada» à segunda recolha seguida sem ela; nada é apagado.
        </p>
      </section>

      <section>
        <h2>2. Importação em massa (JSON)</h2>
        <input type="file" accept="application/json,.json" onChange={(e) => setImportFile(e.target.files?.[0] ?? null)} />{" "}
        <button disabled={busy || !importFile} onClick={() => doImport(true)}>
          Ensaiar (sem escrita)
        </button>{" "}
        <button disabled={busy || !importFile} onClick={() => doImport(false)}>
          Importar
        </button>
        <p className="muted">
          Conjuntos de ensaio fictícios: <code>examples/kf-cap-01/importacao-ensaio.json</code> e{" "}
          <code>importacao-ensaio-v2.json</code>. Repetir a mesma importação não duplica; o mesmo conteúdo com outra
          chave é detectado como duplicado; linhas sem pergunta ou resposta são recusadas.
        </p>
        {importReport && importReport.issues.length > 0 && (
          <div className="table-scroll"><table>
            <thead>
              <tr><th>Linha</th><th>Chave</th><th>Ocorrência</th><th>Detalhe</th></tr>
            </thead>
            <tbody>
              {importReport.issues.map((i, n) => (
                <tr key={n}><td>{i.rowNumber}</td><td>{i.externalKey ?? "—"}</td><td>{i.type}</td><td>{i.message}</td></tr>
              ))}
            </tbody>
          </table></div>
        )}
      </section>

      <section>
        <h2>3. Conteúdos recolhidos e proveniência</h2>
        <p>
          FAQ actuais: <strong>{counts.current}</strong> · versões guardadas: {counts.versions} · alteradas:{" "}
          {counts.changed} · potencialmente retiradas: {counts.removed}{" "}
          <label>
            <input type="checkbox" checked={showHistory} onChange={(e) => setShowHistory(e.target.checked)} /> mostrar
            versões anteriores
          </label>
        </p>
        <div className="table-scroll"><table>
          <thead>
            <tr>
              <th>FAQ</th><th>Pergunta</th><th>Situação na fonte</th><th>Recolhida</th><th>Vista pela última vez</th>
              <th>No circuito</th>
            </tr>
          </thead>
          <tbody>
            {visible.map((i) => (
              <Fragment key={i.id}>
                <tr onClick={() => setOpen(open === i.id ? null : i.id)} style={{ cursor: "pointer" }}>
                  <td>{i.officialFaqId}{!i.current && " (versão anterior)"}{i.simulated && " · SIMULADO"}</td>
                  <td>{i.question}</td>
                  <td>{STATUS_LABEL[i.ingestionStatus] ?? i.ingestionStatus}{i.consecutiveMisses > 0 && ` · ausências: ${i.consecutiveMisses}`}</td>
                  <td>{fmt(i.fetchedAt)}</td>
                  <td>{fmt(i.lastSeenAt)}</td>
                  <td>
                    {i.circuit ? (
                      <Link to={`/qa/${i.circuit.qaId}`} onClick={(e) => e.stopPropagation()}>
                        {i.circuit.curationStatus}
                      </Link>
                    ) : "—"}
                  </td>
                </tr>
                {open === i.id && (
                  <tr>
                    <td colSpan={6}>
                      <div><strong>Resposta recolhida (original):</strong> {i.answer}</div>
                      <div><strong>Fonte:</strong> <code>{i.sourceUrl}</code> {i.sourceTitle && `— ${i.sourceTitle}`}</div>
                      <div><strong>Impressão digital:</strong> <code>{i.contentHash}</code></div>
                      {i.previousVersionId && <div><strong>Versão anterior:</strong> <code>{i.previousVersionId}</code></div>}
                      {i.legalReferences && <div><strong>Referências detectadas:</strong> {i.legalReferences}</div>}
                    </td>
                  </tr>
                )}
              </Fragment>
            ))}
          </tbody>
        </table></div>
      </section>

      <section>
        <h2>4. Circuito comum de tratamento e validação</h2>
        <p className="muted">
          Recolha e importação convergem para a mesma base de Q&amp;A, com o estado de curadoria de cada entrada. Abrir
          uma entrada leva ao circuito de curadoria existente.
        </p>
        <div className="table-scroll"><table>
          <thead>
            <tr><th>Origem</th><th>Chave</th><th>Pergunta</th><th>Estado</th><th>Publicada</th><th>Utilizável em respostas</th><th>Entrada</th></tr>
          </thead>
          <tbody>
            {circuit.map((c) => (
              <tr key={c.qaId}>
                <td>{c.sourceSystem}</td>
                <td>{c.externalKey ?? "—"}</td>
                <td><Link to={`/qa/${c.qaId}`}>{c.question}</Link></td>
                <td>{c.curationStatus}</td>
                <td>{c.published ? "sim" : "não"}</td>
                <td>{c.usableInAnswers ? "sim" : "não"}</td>
                <td>{fmt(c.enteredAt)}</td>
              </tr>
            ))}
          </tbody>
        </table></div>
      </section>

      <section>
        <h2>5. Agendamento periódico</h2>
        <p>
          {overview.schedule.enabled ? "Ligado" : "Desligado (omissão)"} · intervalo {overview.schedule.interval} ·
          máximo de execuções {overview.schedule.maxRuns || "sem limite"} · executadas {overview.schedule.runsDone} ·
          não executadas por sobreposição {overview.schedule.skippedOverlap} ·{" "}
          {overview.schedule.suspended ? "SUSPENSO" : "activo"} · última: {fmt(overview.schedule.lastStart)} —{" "}
          {overview.schedule.lastOutcome}
        </p>
        <button disabled={busy || !overview.schedule.enabled || overview.schedule.suspended}
          onClick={() => run("Agendamento", async () => ((await captureApi.suspend()).suspended ? "suspenso" : "activo"))}>
          Suspender
        </button>{" "}
        <button disabled={busy || !overview.schedule.enabled || !overview.schedule.suspended}
          onClick={() => run("Agendamento", async () => ((await captureApi.resume()).suspended ? "suspenso" : "retomado"))}>
          Retomar
        </button>
      </section>

      <section>
        <h2>6. Execuções recentes</h2>
        <div className="table-scroll"><table>
          <thead><tr><th>Início</th><th>Fim</th><th>Modo</th><th>Estado</th><th>Erro</th></tr></thead>
          <tbody>
            {overview.recentRuns.map((r) => (
              <tr key={r.id}><td>{fmt(r.startedAt)}</td><td>{fmt(r.finishedAt)}</td><td>{r.mode}</td><td>{r.status}</td><td>{r.errorMessage ?? ""}</td></tr>
            ))}
          </tbody>
        </table></div>
      </section>
    </div>
  );
}
