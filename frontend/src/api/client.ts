import type {
  AdminStatusResponse,
  ApproveDraftResult,
  CancelTurnResult,
  ClearTakeoverBlackoutResult,
  ComposeHoldResult,
  ContactDetailResponse,
  ContactListResponse,
  ContactLiveSnapshot,
  ContactMessagesPage,
  ContactPatchRequest,
  ContactPragmaticsResponse,
  ContactPromptResponse,
  ContactStyleProfileResponse,
  ContactSummary,
  DiscardDraftResult,
  FavoriteContactsResponse,
  ForceWakeResult,
  GlobalLiveSummaryResponse,
  JsonValue,
  ModelCatalogCapability,
  ModelCatalogResponse,
  OwnerProfileMutationResponse,
  OwnerProfileResponse,
  PacingAutoFitRequest,
  PacingAutoFitResponse,
  PacingSimulateRequest,
  PacingSimulateResponse,
  PoliciesOverviewResponse,
  PolicyReloadResponse,
  PragmaticsUpdateRequest,
  RefreshModelsResponse,
  ScopeProvenance,
  ScopeType,
  SendHumanMessageResult,
  SessionEvictResult,
  SessionResponse,
  StyleLibraryCloneRequest,
  StyleLibraryCreateRequest,
  StyleLibraryDeleteResult,
  StyleLibraryDetail,
  StyleLibraryExportBundle,
  StyleLibraryExtractRequest,
  StyleLibraryExtractionPreview,
  StyleLibraryImportResult,
  StyleLibraryListResponse,
  StyleLibrarySaveRequest,
  StyleLibraryScopeReference,
  StyleProfileUpdateRequest,
} from './types';

const CSRF_HEADER_NAME = 'X-Envoy-Admin-Request';
const CSRF_HEADER_VALUE = '1';

export class AdminApiError extends Error {
  readonly status: number;
  readonly code: string | null;
  readonly referencingScopes: StyleLibraryScopeReference[];

  constructor(
    status: number,
    message: string,
    code: string | null = null,
    referencingScopes: StyleLibraryScopeReference[] = [],
  ) {
    super(message);
    this.name = 'AdminApiError';
    this.status = status;
    this.code = code;
    this.referencingScopes = referencingScopes;
  }
}

async function requestJson<T>(
  path: string,
  options: {
    method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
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
    let code: string | null = null;
    let referencingScopes: StyleLibraryScopeReference[] = [];
    try {
      const parsed = (await response.json()) as {
        error?: string;
        code?: string;
        referencing_scopes?: StyleLibraryScopeReference[];
      };
      if (parsed && typeof parsed.error === 'string' && parsed.error.trim().length > 0) {
        message = parsed.error;
      }
      if (parsed && typeof parsed.code === 'string' && parsed.code.trim().length > 0) {
        code = parsed.code;
      }
      if (parsed && Array.isArray(parsed.referencing_scopes)) {
        referencingScopes = parsed.referencing_scopes;
      }
    } catch {
      // Fall back to statusText.
    }
    throw new AdminApiError(response.status, message, code, referencingScopes);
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

  getFavoriteContacts(): Promise<FavoriteContactsResponse> {
    return requestJson<FavoriteContactsResponse>('/admin/api/contacts/favorites');
  },

  updateFavoriteContacts(chatIds: number[]): Promise<FavoriteContactsResponse> {
    return requestJson<FavoriteContactsResponse>('/admin/api/contacts/favorites', {
      method: 'PUT',
      body: { chat_ids: chatIds },
    });
  },

  getContact(chatId: number): Promise<ContactDetailResponse> {
    return requestJson<ContactDetailResponse>(`/admin/api/contacts/${chatId}`);
  },

  getContactPrompt(chatId: number): Promise<ContactPromptResponse> {
    return requestJson<ContactPromptResponse>(`/admin/api/contacts/${chatId}/prompt`);
  },

  getContactStyleProfile(chatId: number): Promise<ContactStyleProfileResponse> {
    return requestJson<ContactStyleProfileResponse>(`/admin/api/contacts/${chatId}/style-profile`);
  },

  refreshContactStyleProfile(chatId: number): Promise<ContactStyleProfileResponse> {
    return requestJson<ContactStyleProfileResponse>(
      `/admin/api/contacts/${chatId}/style-profile/refresh`,
      { method: 'POST' },
    );
  },

  updateContactStyleProfile(
    chatId: number,
    payload: StyleProfileUpdateRequest,
  ): Promise<ContactStyleProfileResponse> {
    return requestJson<ContactStyleProfileResponse>(
      `/admin/api/contacts/${chatId}/style-profile`,
      {
        method: 'PUT',
        body: payload,
      },
    );
  },

  deleteContactStyleProfile(chatId: number): Promise<ContactStyleProfileResponse> {
    return requestJson<ContactStyleProfileResponse>(
      `/admin/api/contacts/${chatId}/style-profile`,
      { method: 'DELETE' },
    );
  },

  getContactPragmatics(chatId: number): Promise<ContactPragmaticsResponse> {
    return requestJson<ContactPragmaticsResponse>(`/admin/api/contacts/${chatId}/pragmatics`);
  },

  refreshContactPragmatics(chatId: number): Promise<ContactPragmaticsResponse> {
    return requestJson<ContactPragmaticsResponse>(
      `/admin/api/contacts/${chatId}/pragmatics/refresh`,
      { method: 'POST' },
    );
  },

  updateContactPragmatics(
    chatId: number,
    payload: PragmaticsUpdateRequest,
  ): Promise<ContactPragmaticsResponse> {
    return requestJson<ContactPragmaticsResponse>(`/admin/api/contacts/${chatId}/pragmatics`, {
      method: 'PUT',
      body: payload,
    });
  },

  deleteContactPragmatics(chatId: number): Promise<ContactPragmaticsResponse> {
    return requestJson<ContactPragmaticsResponse>(`/admin/api/contacts/${chatId}/pragmatics`, {
      method: 'DELETE',
    });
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

  // Live Contact Monitor & Control Plane (ADR 0009 §2–§3)
  getLiveSummary(): Promise<GlobalLiveSummaryResponse> {
    return requestJson<GlobalLiveSummaryResponse>('/admin/api/live/summary');
  },

  getContactLive(chatId: number): Promise<ContactLiveSnapshot> {
    return requestJson<ContactLiveSnapshot>(`/admin/api/contacts/${chatId}/live`);
  },

  getContactMessages(
    chatId: number,
    params: {
      limit?: number;
      beforeMsgId?: number;
      afterMsgId?: number;
    } = {},
  ): Promise<ContactMessagesPage> {
    const search = new URLSearchParams();
    if (params.limit !== undefined) {
      search.set('limit', String(params.limit));
    }
    if (params.beforeMsgId !== undefined) {
      search.set('before_msg_id', String(params.beforeMsgId));
    }
    if (params.afterMsgId !== undefined) {
      search.set('after_msg_id', String(params.afterMsgId));
    }
    const qs = search.toString();
    return requestJson<ContactMessagesPage>(
      `/admin/api/contacts/${chatId}/messages${qs ? `?${qs}` : ''}`,
    );
  },

  forceWakeContact(chatId: number, steeringHint?: string): Promise<ForceWakeResult> {
    const trimmed = steeringHint?.trim();
    return requestJson<ForceWakeResult>(`/admin/api/contacts/${chatId}/wake`, {
      method: 'POST',
      body: trimmed ? { steering_hint: trimmed } : undefined,
    });
  },

  cancelContactTurn(chatId: number, cancelOutboundJob = true): Promise<CancelTurnResult> {
    return requestJson<CancelTurnResult>(`/admin/api/contacts/${chatId}/cancel-turn`, {
      method: 'POST',
      body: { cancel_outbound_job: cancelOutboundJob },
    });
  },

  evictContactSession(chatId: number): Promise<SessionEvictResult> {
    return requestJson<SessionEvictResult>(`/admin/api/contacts/${chatId}/session`, {
      method: 'DELETE',
    });
  },

  clearTakeoverBlackout(chatId: number): Promise<ClearTakeoverBlackoutResult> {
    return requestJson<ClearTakeoverBlackoutResult>(
      `/admin/api/contacts/${chatId}/takeover-blackout`,
      {
        method: 'DELETE',
      },
    );
  },

  setComposeHold(chatId: number, active: boolean): Promise<ComposeHoldResult> {
    return requestJson<ComposeHoldResult>(`/admin/api/contacts/${chatId}/compose-hold`, {
      method: 'POST',
      body: { active },
    });
  },

  sendHumanMessage(
    chatId: number,
    payload: { text: string; replyToMsgId?: number | null; markRead?: boolean },
  ): Promise<SendHumanMessageResult> {
    const body: Record<string, unknown> = {
      text: payload.text,
      mark_read: payload.markRead ?? true,
    };
    if (payload.replyToMsgId !== undefined && payload.replyToMsgId !== null) {
      body.reply_to_msg_id = payload.replyToMsgId;
    }
    return requestJson<SendHumanMessageResult>(`/admin/api/contacts/${chatId}/send-human`, {
      method: 'POST',
      body,
    });
  },

  approveDraft(draftId: string, editedBubbles?: string[]): Promise<ApproveDraftResult> {
    return requestJson<ApproveDraftResult>(
      `/admin/api/drafts/${encodeURIComponent(draftId)}/approve`,
      {
        method: 'POST',
        body:
          editedBubbles && editedBubbles.length > 0
            ? { edited_bubbles: editedBubbles }
            : undefined,
      },
    );
  },

  discardDraft(draftId: string): Promise<DiscardDraftResult> {
    return requestJson<DiscardDraftResult>(`/admin/api/drafts/${encodeURIComponent(draftId)}`, {
      method: 'DELETE',
    });
  },

  // Reusable Style Profile Library (ADR 0017 §4–§5)
  listStyleLibrary(): Promise<StyleLibraryListResponse> {
    return requestJson<StyleLibraryListResponse>('/admin/api/style-library');
  },

  getStyleLibraryProfile(slug: string): Promise<StyleLibraryDetail> {
    return requestJson<StyleLibraryDetail>(`/admin/api/style-library/${encodeURIComponent(slug)}`);
  },

  createStyleLibraryProfile(payload: StyleLibraryCreateRequest): Promise<StyleLibraryDetail> {
    return requestJson<StyleLibraryDetail>('/admin/api/style-library', {
      method: 'POST',
      body: payload,
    });
  },

  updateStyleLibraryProfile(
    slug: string,
    payload: StyleLibrarySaveRequest,
  ): Promise<StyleLibraryDetail> {
    return requestJson<StyleLibraryDetail>(
      `/admin/api/style-library/${encodeURIComponent(slug)}`,
      {
        method: 'PUT',
        body: payload,
      },
    );
  },

  cloneStyleLibraryProfile(
    slug: string,
    payload: StyleLibraryCloneRequest,
  ): Promise<StyleLibraryDetail> {
    return requestJson<StyleLibraryDetail>(
      `/admin/api/style-library/${encodeURIComponent(slug)}/clone`,
      {
        method: 'POST',
        body: payload,
      },
    );
  },

  deleteStyleLibraryProfile(slug: string, force = false): Promise<StyleLibraryDeleteResult> {
    const qs = force ? '?force=true' : '';
    return requestJson<StyleLibraryDeleteResult>(
      `/admin/api/style-library/${encodeURIComponent(slug)}${qs}`,
      { method: 'DELETE' },
    );
  },

  extractStyleLibraryPreview(
    payload: StyleLibraryExtractRequest,
  ): Promise<StyleLibraryExtractionPreview> {
    return requestJson<StyleLibraryExtractionPreview>('/admin/api/style-library/extract', {
      method: 'POST',
      body: payload,
    });
  },

  exportStyleLibraryProfile(
    slug: string,
    includeStickers = false,
  ): Promise<StyleLibraryExportBundle> {
    const qs = includeStickers ? '?include_stickers=true' : '?include_stickers=false';
    return requestJson<StyleLibraryExportBundle>(
      `/admin/api/style-library/${encodeURIComponent(slug)}/export${qs}`,
    );
  },

  importStyleLibraryProfile(
    bundle: unknown,
    options: { dryRun?: boolean; targetSlug?: string; overwrite?: boolean } = {},
  ): Promise<StyleLibraryImportResult> {
    const search = new URLSearchParams();
    search.set('dry_run', options.dryRun ? 'true' : 'false');
    if (options.targetSlug) {
      search.set('target_slug', options.targetSlug);
    }
    if (options.overwrite !== undefined) {
      search.set('overwrite', options.overwrite ? 'true' : 'false');
    }
    return requestJson<StyleLibraryImportResult>(
      `/admin/api/style-library/import?${search.toString()}`,
      {
        method: 'POST',
        body: bundle,
      },
    );
  },

  // Owner Profile Editor (ADR 0019 §2)
  getOwnerProfile(): Promise<OwnerProfileResponse> {
    return requestJson<OwnerProfileResponse>('/admin/api/owner-profile');
  },

  updateOwnerProfile(
    content: string,
    evictActiveSessions = false,
  ): Promise<OwnerProfileMutationResponse> {
    return requestJson<OwnerProfileMutationResponse>('/admin/api/owner-profile', {
      method: 'PUT',
      body: {
        content,
        evict_active_sessions: evictActiveSessions,
      },
    });
  },

  resetOwnerProfile(evictActiveSessions = false): Promise<OwnerProfileMutationResponse> {
    const qs = evictActiveSessions ? '?evict_active_sessions=true' : '?evict_active_sessions=false';
    return requestJson<OwnerProfileMutationResponse>(`/admin/api/owner-profile${qs}`, {
      method: 'DELETE',
    });
  },

  // Provider-Backed Model Catalog (ADR 0019 §4)
  getModels(
    params: {
      q?: string;
      capability?: ModelCatalogCapability;
      provider?: string;
      limit?: number;
    } = {},
  ): Promise<ModelCatalogResponse> {
    const search = new URLSearchParams();
    if (params.q && params.q.trim().length > 0) {
      search.set('q', params.q.trim());
    }
    if (params.capability) {
      search.set('capability', params.capability);
    }
    if (params.provider && params.provider.trim().length > 0) {
      search.set('provider', params.provider.trim());
    }
    if (params.limit !== undefined) {
      search.set('limit', String(params.limit));
    }
    const qs = search.toString();
    return requestJson<ModelCatalogResponse>(`/admin/api/models${qs ? `?${qs}` : ''}`);
  },

  refreshModels(provider?: string): Promise<RefreshModelsResponse> {
    const trimmed = provider?.trim();
    return requestJson<RefreshModelsResponse>('/admin/api/models/refresh', {
      method: 'POST',
      body: trimmed ? { provider: trimmed } : {},
    });
  },
};
