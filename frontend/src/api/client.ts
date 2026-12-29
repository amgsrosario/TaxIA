import type {
  ApiErrorBody,
  ApplicabilityRuleKind,
  AuthUser,
  CurationUpdateRequest,
  DemoAskResponse,
  KnowledgeCurationStatus,
  KnowledgeQaApplicability,
  KnowledgeQaDetail,
  KnowledgeQaSummary,
  KnowledgeTopic,
  LoginRequest,
  LoginResponse,
  PageResponse,
  SourceReference,
  StaffUserSummary,
  SourceReferenceRequest,
} from "./types";

/**
 * Base da API. Por omissão é relativa (vazia): os pedidos vão para /api/... no mesmo host e
 * porta que serviram o frontend, e o dev server do Vite encaminha-os para o backend local. Assim o
 * browser (no próprio portátil ou noutra máquina da LAN) nunca precisa de chegar à porta 8081.
 * VITE_TAXIA_API_BASE_URL continua a ser um override explícito (ex.: http://localhost:8081);
 * a barra final, se existir, é removida porque todos os paths começam por "/".
 */
const BASE_URL: string = (
  (import.meta.env.VITE_TAXIA_API_BASE_URL as string | undefined)?.trim() ?? ""
).replace(/\/+$/, "");

/** Erro de API com mensagem apresentável (nunca stack traces). */
export class ApiError extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

let authToken: string | null = null;
let onUnauthorized: (() => void) | null = null;

/** Token mantido em memória no cliente (nunca em logs). */
export function setAuthToken(token: string | null): void {
  authToken = token;
}

export function setUnauthorizedHandler(handler: () => void): void {
  onUnauthorized = handler;
}

function friendlyMessage(status: number, body: ApiErrorBody | null): string {
  if (body?.message && status !== 500) return body.message;
  switch (status) {
    case 401:
      return "Sessão expirada ou credenciais inválidas. Inicie sessão novamente.";
    case 403:
      return "Sem permissões para esta operação.";
    case 404:
      return "Registo não encontrado.";
    case 400:
      return body?.message ?? "Pedido inválido — verifique os campos.";
    case 409:
      return body?.message ?? "Conflito: a operação não é permitida no estado actual.";
    default:
      return "Erro inesperado do servidor. Tente novamente.";
  }
}

async function request<T>(
  method: string,
  path: string,
  body?: unknown,
): Promise<T> {
  let response: Response;
  try {
    response = await fetch(`${BASE_URL}${path}`, {
      method,
      headers: {
        ...(body !== undefined ? { "Content-Type": "application/json" } : {}),
        ...(authToken ? { Authorization: `Bearer ${authToken}` } : {}),
      },
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw new ApiError(0, "NETWORK", "Não foi possível contactar o servidor TaxIA.");
  }

  if (response.status === 401) {
    onUnauthorized?.();
    throw new ApiError(401, "UNAUTHORIZED", friendlyMessage(401, null));
  }

  if (!response.ok) {
    let errorBody: ApiErrorBody | null = null;
    try {
      errorBody = (await response.json()) as ApiErrorBody;
    } catch {
      /* corpo não-JSON — usa mensagem genérica */
    }
    throw new ApiError(
      response.status,
      errorBody?.code ?? "ERROR",
      friendlyMessage(response.status, errorBody),
    );
  }

  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
}

// ── Autenticação ────────────────────────────────────────────────────────────

export function login(payload: LoginRequest): Promise<LoginResponse> {
  return request<LoginResponse>("POST", "/api/v1/auth/login", payload);
}

export function fetchMe(): Promise<AuthUser> {
  return request<AuthUser>("GET", "/api/v1/auth/me");
}

/**
 * Mudança da própria password (ADR-006). Termina todas as sessões, incluindo a actual:
 * o chamador deve terminar a sessão local e pedir novo login.
 */
export function changeOwnPassword(currentPassword: string, newPassword: string): Promise<void> {
  return request<void>("POST", "/api/v1/auth/password", { currentPassword, newPassword });
}

/** Termina todas as sessões do próprio utilizador, incluindo a actual. */
export function logoutAllSessions(): Promise<void> {
  return request<void>("POST", "/api/v1/auth/logout-all");
}

// ── Administração de utilizadores staff (ADMIN) ─────────────────────────────

export function listStaffUsers(): Promise<StaffUserSummary[]> {
  return request<StaffUserSummary[]>("GET", "/api/v1/admin/users");
}

export function revokeStaffSessions(id: string, reason: string): Promise<void> {
  return request<void>("POST", `/api/v1/admin/users/${encodeURIComponent(id)}/sessions/revoke`, { reason });
}

export function resetStaffPassword(id: string, temporaryPassword: string, reason: string): Promise<void> {
  return request<void>("POST", `/api/v1/admin/users/${encodeURIComponent(id)}/password-reset`, {
    temporaryPassword,
    reason,
  });
}

export function disableStaffUser(id: string, reason: string): Promise<void> {
  return request<void>("POST", `/api/v1/admin/users/${encodeURIComponent(id)}/disable`, { reason });
}

export function reactivateStaffUser(id: string, reason: string): Promise<void> {
  return request<void>("POST", `/api/v1/admin/users/${encodeURIComponent(id)}/reactivate`, { reason });
}

// ── Conhecimento Q&A ───────────────────────────────────────────────────────

export function listQa(params: {
  status?: KnowledgeCurationStatus | "";
  topic?: KnowledgeTopic | "";
  page?: number;
  size?: number;
}): Promise<PageResponse<KnowledgeQaSummary>> {
  const query = new URLSearchParams();
  if (params.status) query.set("status", params.status);
  if (params.topic) query.set("topic", params.topic);
  query.set("page", String(params.page ?? 0));
  query.set("size", String(params.size ?? 50));
  return request<PageResponse<KnowledgeQaSummary>>(
    "GET",
    `/api/v1/admin/knowledge/qa?${query.toString()}`,
  );
}

export function getQaDetail(id: string): Promise<KnowledgeQaDetail> {
  return request<KnowledgeQaDetail>("GET", `/api/v1/admin/knowledge/qa/${id}`);
}

export function updateCuration(
  id: string,
  payload: CurationUpdateRequest,
): Promise<KnowledgeQaDetail> {
  return request<KnowledgeQaDetail>(
    "PATCH",
    `/api/v1/admin/knowledge/qa/${id}/curation`,
    payload,
  );
}

export function markPendingReview(id: string): Promise<void> {
  return request<void>("POST", `/api/v1/admin/knowledge/qa/${id}/pending-review`);
}

/**
 * Cria uma nova versão (não publicada) de um caso publicado, com cópia do conteúdo, fontes e
 * exclusões. A versão publicada continua a responder (ADR-005).
 */
export function createVersion(id: string): Promise<KnowledgeQaDetail> {
  return request<KnowledgeQaDetail>("POST", `/api/v1/admin/knowledge/qa/${id}/versions`);
}

/** Valida a versão que o revisor leu (expectedVersion): se mudou entretanto, 409 (ADR-005). */
export function validateQa(id: string, reviewerName: string, expectedVersion: number): Promise<void> {
  const query = new URLSearchParams({ reviewerName, expectedVersion: String(expectedVersion) });
  return request<void>(
    "POST",
    `/api/v1/admin/knowledge/qa/${id}/validate?${query.toString()}`,
  );
}

export function rejectQa(
  id: string,
  reviewerName: string,
  reason: string,
): Promise<void> {
  const query = new URLSearchParams({ reviewerName, reason });
  return request<void>(
    "POST",
    `/api/v1/admin/knowledge/qa/${id}/reject?${query.toString()}`,
  );
}

export function markOutdated(id: string): Promise<void> {
  return request<void>("POST", `/api/v1/admin/knowledge/qa/${id}/outdated`);
}

export function archiveQa(id: string): Promise<void> {
  return request<void>("POST", `/api/v1/admin/knowledge/qa/${id}/archive`);
}

export function listSources(id: string): Promise<SourceReference[]> {
  return request<SourceReference[]>("GET", `/api/v1/admin/knowledge/qa/${id}/sources`);
}

export function addSource(
  id: string,
  payload: SourceReferenceRequest,
): Promise<SourceReference> {
  return request<SourceReference>(
    "POST",
    `/api/v1/admin/knowledge/qa/${id}/sources`,
    payload,
  );
}

// ── Âmbito de aplicação (M4-SCOPE-V2) ───────────────────────────────────────

const applicabilityPath = (id: string) => `/api/v1/admin/knowledge/qa/${id}/applicability`;

export function getApplicability(id: string): Promise<KnowledgeQaApplicability> {
  return request<KnowledgeQaApplicability>("GET", applicabilityPath(id));
}

export function addApplicabilityRule(
  id: string,
  marker: string,
  note: string | null,
  kind: ApplicabilityRuleKind = "EXCLUDES",
): Promise<KnowledgeQaApplicability> {
  return request<KnowledgeQaApplicability>("POST", `${applicabilityPath(id)}/rules`, { marker, note, kind });
}

/** Não publicada: remove. Publicada: só pede a remoção (continua efectiva até aprovação). */
export function removeApplicabilityRule(id: string, marker: string): Promise<KnowledgeQaApplicability> {
  return request<KnowledgeQaApplicability>(
    "DELETE",
    `${applicabilityPath(id)}/rules/${encodeURIComponent(marker)}`,
  );
}

export function approveApplicabilityRemoval(
  id: string,
  marker: string,
  reviewerName: string,
): Promise<KnowledgeQaApplicability> {
  const query = new URLSearchParams({ reviewerName });
  return request<KnowledgeQaApplicability>(
    "POST",
    `${applicabilityPath(id)}/rules/${encodeURIComponent(marker)}/approve-removal?${query.toString()}`,
  );
}

export function cancelApplicabilityRemoval(id: string, marker: string): Promise<KnowledgeQaApplicability> {
  return request<KnowledgeQaApplicability>(
    "POST",
    `${applicabilityPath(id)}/rules/${encodeURIComponent(marker)}/cancel-removal`,
  );
}

export function markApplicabilityReviewed(id: string, reviewerName: string): Promise<KnowledgeQaApplicability> {
  const query = new URLSearchParams({ reviewerName });
  return request<KnowledgeQaApplicability>("POST", `${applicabilityPath(id)}/reviewed?${query.toString()}`);
}

// --- C8 / ADR-008: verificação de actualidade das fontes. O estado é calculado pelo servidor;
// estas acções só registam factos governados (data e responsável vêm do servidor). ---

export function verifySource(id: string, sourceId: string, consolidatedVersionConfirmed: boolean): Promise<SourceReference> {
  return request<SourceReference>("POST", `/api/v1/admin/knowledge/qa/${id}/sources/${sourceId}/verification`,
    { consolidatedVersionConfirmed });
}

export function revokeSourceVerification(id: string, sourceId: string): Promise<SourceReference> {
  return request<SourceReference>("DELETE", `/api/v1/admin/knowledge/qa/${id}/sources/${sourceId}/verification`);
}

export function setSourceStableMatter(id: string, sourceId: string, stableMatter: boolean, reason: string | null): Promise<SourceReference> {
  return request<SourceReference>("PUT", `/api/v1/admin/knowledge/qa/${id}/sources/${sourceId}/stable-matter`,
    { stableMatter, reason });
}

/** Remove uma fonte errada. O backend recusa deixar um caso validado/publicado sem fontes. */
export function removeSource(id: string, sourceId: string): Promise<void> {
  return request<void>(
    "DELETE",
    `/api/v1/admin/knowledge/qa/${id}/sources/${sourceId}`,
  );
}

// NOTA DELIBERADA: os endpoints de publicação (/publish, /publish-replacing, /unpublish, /reindex)
// e a pergunta de administração (/admin/ai/ask, vista INTERNAL com diagnóstico e
// systemPrompt) EXISTEM no backend mas NÃO têm função neste cliente — o
// backoffice não publica nem cria embeddings. A omissão é um guard rail, não
// um esquecimento.
//
// Única excepção deliberada: /admin/ai/demo/ask, a pergunta de demonstração
// (vista DEMO). Envia apenas a pergunta e recebe apenas a projecção limpa.

// ── Perguntar à TaxIA (demonstração) ────────────────────────────────────────

export function askTaxia(question: string): Promise<DemoAskResponse> {
  return request<DemoAskResponse>("POST", "/api/v1/admin/ai/demo/ask", { question });
}

// ── Saúde do sistema ────────────────────────────────────────────────────────

export function fetchHealth(): Promise<{ status: string }> {
  // /api/v1/health (permitAll) — o /actuator está fora da configuração CORS.
  return request<{ status: string }>("GET", "/api/v1/health");
}

// ── KF-CAP-01: captação de conhecimento (aplicação experimental) ─────────────

export type CaptureRunView = {
  id: string; mode: string; status: string; startedAt: string; finishedAt: string | null;
  reportJson: string | null; errorMessage: string | null;
};
export type CaptureScheduleStatus = {
  enabled: boolean; suspended: boolean; running: boolean; interval: string; maxRuns: number;
  runsDone: number; skippedOverlap: number; lastStart: string | null; lastOutcome: string;
};
export type CaptureOverview = {
  sourceMode: "SIMULADO" | "REAL"; sourceLabel: string; collectionAllowedHere: boolean; sourceBaseUrl: string; allowedHosts: string[];
  collectionEnabled: boolean; collectSourceSystem: string; importSources: string[];
  schedule: CaptureScheduleStatus; simulatedSourceState: number | null; recentRuns: CaptureRunView[];
};
export type CaptureCircuitEntry = {
  qaId: string; sourceSystem: string; externalKey: string | null; question: string; curationStatus: string;
  published: boolean; usableInAnswers: boolean; enteredAt: string;
};
export type CaptureAcquiredItem = {
  id: string; officialFaqId: string; subcategory: string | null; question: string; answer: string;
  sourceUrl: string; sourceTitle: string | null; fetchedAt: string; lastSeenAt: string; contentHash: string;
  ingestionStatus: string; current: boolean; sourceChanged: boolean; sourceRemoved: boolean;
  consecutiveMisses: number; previousVersionId: string | null; legalReferences: string | null;
  origin: "SIMULADA" | "REAL" | "DESCONHECIDA"; circuit: CaptureCircuitEntry | null;
};
export type CaptureRunResult = {
  runId: string; status: string;
  report: Record<string, unknown> & { newItems?: number; changedItems?: number; unchangedItems?: number };
};
export type QaImportReport = {
  totalRows: number; imported: number; updated: number; skipped: number; duplicated: number; invalid: number;
  warnings: number; dryRun: boolean;
  issues: { rowNumber: number; externalKey: string | null; type: string; message: string }[];
};

export const captureApi = {
  overview: () => request<CaptureOverview>("GET", "/api/v1/admin/capture/overview"),
  acquired: () => request<CaptureAcquiredItem[]>("GET", "/api/v1/admin/capture/acquired"),
  circuit: () => request<CaptureCircuitEntry[]>("GET", "/api/v1/admin/capture/circuit"),
  collect: () => request<CaptureRunResult>("POST", "/api/v1/admin/capture/collect", {}),
  suspend: () => request<CaptureScheduleStatus>("POST", "/api/v1/admin/capture/schedule/suspend"),
  resume: () => request<CaptureScheduleStatus>("POST", "/api/v1/admin/capture/schedule/resume"),
  setSimulatedState: (state: 1 | 2) =>
    request<{ state: number }>("POST", `/api/v1/admin/capture/simulated-source/state/${state}`),
};

/** Importação em massa (JSON), pelo endpoint de importação de Q&A existente. */
export async function importQaJson(file: File, sourceSystem: string, dryRun: boolean): Promise<QaImportReport> {
  const form = new FormData();
  form.append("file", file);
  form.append("request", new Blob([JSON.stringify({ format: "JSON", sourceSystem, dryRun, limit: 0 })],
    { type: "application/json" }));
  let response: Response;
  try {
    response = await fetch(`${BASE_URL}/api/v1/admin/knowledge/qa/import`, {
      method: "POST",
      headers: authToken ? { Authorization: `Bearer ${authToken}` } : {},
      body: form,
    });
  } catch {
    throw new ApiError(0, "NETWORK", "Não foi possível contactar o servidor TaxIA.");
  }
  if (response.status === 401) {
    onUnauthorized?.();
    throw new ApiError(401, "UNAUTHORIZED", friendlyMessage(401, null));
  }
  if (!response.ok) {
    let errorBody: ApiErrorBody | null = null;
    try { errorBody = (await response.json()) as ApiErrorBody; } catch { /* sem corpo */ }
    throw new ApiError(response.status, errorBody?.code ?? "ERROR", friendlyMessage(response.status, errorBody));
  }
  return (await response.json()) as QaImportReport;
}
