import type {
  AdminStatusResponse,
  ContactDetailResponse,
  ContactListResponse,
  ContactPatchRequest,
  ContactPromptResponse,
  ContactSummary,
  JsonValue,
  PacingAutoFitRequest,
  PacingAutoFitResponse,
  PacingSimulateRequest,
  PacingSimulateResponse,
  PoliciesOverviewResponse,
  PolicyReloadResponse,
  ScopeProvenance,
  ScopeType,
  SessionResponse,
} from './types';

const CSRF_HEADER_NAME = 'X-Envoy-Admin-Request';
const CSRF_HEADER_VALUE = '1';

export class AdminApiError extends Error {
  readonly status: number;

  constructor(status: number, message: string) {
    super(message);
    this.name = 'AdminApiError';
    this.status = status;
  }
}

async function requestJson<T>(
  path: string,
  options: {
    method?: 'GET' | 'POST' | 'PATCH' | 'DELETE';
    body?: unknown;
    includeCsrf?: boolean;
  } = {},
): Promise<T> {
  const method = options.method ?? 'GET';
  const headers: Record<string, string> = {
    Accept: 'application/json',
  };
  if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json';
  }
  const shouldIncludeCsrf = options.includeCsrf ?? method !== 'GET';
  if (shouldIncludeCsrf) {
    headers[CSRF_HEADER_NAME] = CSRF_HEADER_VALUE;
  }

  const response = await fetch(path, {
    method,
    credentials: 'same-origin',
    headers,
    body: options.body !== undefined ? JSON.stringify(options.body) : undefined,
  });

  if (!response.ok) {
    let message = response.statusText || `HTTP ${response.status}`;
    try {
      const parsed = (await response.json()) as { error?: string };
      if (parsed && typeof parsed.error === 'string' && parsed.error.trim().length > 0) {
        message = parsed.error;
      }
    } catch {
      // Fall back to statusText.
    }
    throw new AdminApiError(response.status, message);
  }

  return (await response.json()) as T;
}

export const adminApi = {
  getSession(): Promise<SessionResponse> {
    return requestJson<SessionResponse>('/admin/api/auth/session');
  },

  login(token: string): Promise<SessionResponse> {
    return requestJson<SessionResponse>('/admin/api/auth/login', {
      method: 'POST',
      body: { token },
      includeCsrf: false,
    });
  },

  logout(): Promise<SessionResponse> {
    return requestJson<SessionResponse>('/admin/api/auth/logout', {
      method: 'POST',
    });
  },

  getStatus(): Promise<AdminStatusResponse> {
    return requestJson<AdminStatusResponse>('/admin/api/status');
  },

  getPolicies(): Promise<PoliciesOverviewResponse> {
    return requestJson<PoliciesOverviewResponse>('/admin/api/policies');
  },

  patchPolicyScope(
    scopeType: ScopeType,
    scopeKey: string,
    payload: { fields?: Record<string, JsonValue>; clear_fields?: string[] },
  ): Promise<ScopeProvenance> {
    return requestJson<ScopeProvenance>(
      `/admin/api/policies/${encodeURIComponent(scopeType)}/${encodeURIComponent(scopeKey)}`,
      {
        method: 'PATCH',
        body: payload,
      },
    );
  },

  resetPolicyScope(scopeType: ScopeType, scopeKey: string): Promise<{ reset: boolean }> {
    return requestJson<{ reset: boolean }>(
      `/admin/api/policies/${encodeURIComponent(scopeType)}/${encodeURIComponent(scopeKey)}`,
      { method: 'DELETE' },
    );
  },

  resetPolicyField(
    scopeType: ScopeType | string,
    scopeKey: string,
    fieldPath: string,
  ): Promise<ScopeProvenance> {
    return requestJson<ScopeProvenance>(
      `/admin/api/policies/${encodeURIComponent(scopeType)}/${encodeURIComponent(scopeKey)}/fields/${fieldPath}`,
      { method: 'DELETE' },
    );
  },

  reloadPolicies(): Promise<PolicyReloadResponse> {
    return requestJson<PolicyReloadResponse>('/admin/api/policies/reload', {
      method: 'POST',
    });
  },

  async exportEffectiveYaml(): Promise<string> {
    const response = await fetch('/admin/api/policies/export', {
      method: 'GET',
      credentials: 'same-origin',
      headers: { Accept: 'application/yaml, text/plain' },
    });
    if (!response.ok) {
      throw new AdminApiError(response.status, response.statusText || `HTTP ${response.status}`);
    }
    return response.text();
  },

  listContacts(params: {
    tags?: string[];
    mode?: string;
    pausedOnly?: boolean;
    includeUnconfigured?: boolean;
  } = {}): Promise<ContactListResponse> {
    const search = new URLSearchParams();
    if (params.tags && params.tags.length > 0) {
      for (const tag of params.tags) {
        search.append('tags', tag);
      }
    }
    if (params.mode) {
      search.set('mode', params.mode);
    }
    if (params.pausedOnly) {
      search.set('paused_only', 'true');
    }
    if (params.includeUnconfigured) {
      search.set('include_unconfigured', 'true');
    }
    const qs = search.toString();
    return requestJson<ContactListResponse>(`/admin/api/contacts${qs ? `?${qs}` : ''}`);
  },

  getContact(chatId: number): Promise<ContactDetailResponse> {
    return requestJson<ContactDetailResponse>(`/admin/api/contacts/${chatId}`);
  },

  getContactPrompt(chatId: number): Promise<ContactPromptResponse> {
    return requestJson<ContactPromptResponse>(`/admin/api/contacts/${chatId}/prompt`);
  },

  patchContact(chatId: number, patch: ContactPatchRequest): Promise<ContactDetailResponse> {
    return requestJson<ContactDetailResponse>(`/admin/api/contacts/${chatId}`, {
      method: 'PATCH',
      body: patch,
    });
  },

  pauseContact(chatId: number, reason?: string): Promise<ContactSummary> {
    const normalizedReason = reason && reason.trim() ? reason.trim() : 'Paused by admin';
    return requestJson<ContactSummary>(`/admin/api/contacts/${chatId}/pause`, {
      method: 'POST',
      body: { reason: normalizedReason },
    });
  },

  resumeContact(chatId: number): Promise<ContactSummary> {
    return requestJson<ContactSummary>(`/admin/api/contacts/${chatId}/resume`, {
      method: 'POST',
    });
  },

  simulatePacing(request: PacingSimulateRequest): Promise<PacingSimulateResponse> {
    return requestJson<PacingSimulateResponse>('/admin/api/pacing/simulate', {
      method: 'POST',
      body: request,
    });
  },

  autoFitPacing(request: PacingAutoFitRequest): Promise<PacingAutoFitResponse> {
    return requestJson<PacingAutoFitResponse>('/admin/api/pacing/autofit', {
      method: 'POST',
      body: request,
    });
  },
};
