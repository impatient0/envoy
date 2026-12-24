import { useCallback, useEffect, useMemo, useState } from 'react';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { ArrowLeft } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { formatShortTimestamp } from '../../api/policySections';
import type { ContactDetailResponse, PoliciesOverviewResponse } from '../../api/types';
import { PauseResumeButton } from '../../ui/composites';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  Chip,
  CollapsibleReveal,
  Modal,
  Select,
  TextInput,
  UnderlineTabs,
  type SelectOption,
} from '../../ui/primitives';
import { PacingWorkbench } from '../pacing/PacingWorkbench';
import { PolicyScopeEditor } from '../policies/PolicyScopeEditor';
import { StyleProfileTierPanel } from '../style/StyleProfileTierPanel';
import { LiveMonitorTab } from './LiveMonitorTab';
import { PromptInspectorTab } from './PromptInspectorTab';
import { StyleProfileTab } from './StyleProfileTab';

type ContactTab = 'live' | 'policy' | 'prompt' | 'style' | 'pacing';

// ADR 0009 §3, ADR 0012 §3: Live Monitor first, Policy & Identity default when ?tab= is omitted.
const CONTACT_TABS: readonly { id: ContactTab; label: string }[] = [
  { id: 'live', label: 'Live Monitor' },
  { id: 'policy', label: 'Policy & Identity' },
  { id: 'prompt', label: 'Prompt Inspector' },
  { id: 'style', label: 'Style Profile' },
  { id: 'pacing', label: 'Pacing Workbench' },
];

function parseContactTab(raw: string | null): ContactTab {
  if (raw === 'live' || raw === 'policy' || raw === 'prompt' || raw === 'style' || raw === 'pacing') {
    return raw;
  }
  return 'policy';
}

export function ContactDetailPage({
  policies,
  onPoliciesRefresh,
}: {
  policies: PoliciesOverviewResponse | null;
  onPoliciesRefresh: () => Promise<void>;
}) {
  const { chatId: rawChatId } = useParams();
  const [searchParams, setSearchParams] = useSearchParams();
  const navigate = useNavigate();
  const chatId = Number(rawChatId);

  const activeTab = parseContactTab(searchParams.get('tab'));

  const handleTabChange = useCallback(
    (next: ContactTab) => {
      setSearchParams(
        (prev) => {
          const updated = new URLSearchParams(prev);
          if (next === 'policy') {
            updated.delete('tab');
          } else {
            updated.set('tab', next);
          }
          return updated;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );

  const [detail, setDetail] = useState<ContactDetailResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  // Identity card draft state
  const [draftTags, setDraftTags] = useState<string[]>([]);
  const [draftExternalPeerId, setDraftExternalPeerId] = useState('');
  const [draftModeOverride, setDraftModeOverride] = useState('');
  const [identitySaving, setIdentitySaving] = useState(false);
  const [identityError, setIdentityError] = useState<string | null>(null);

  const [pauseOpen, setPauseOpen] = useState(false);
  const [pauseReason, setPauseReason] = useState('');
  const [pauseBusy, setPauseBusy] = useState(false);
  const [liveTempAutonomy, setLiveTempAutonomy] = useState<{
    chatId: number;
    active: boolean;
    earliestDeadlineAt: string | null;
  } | null>(null);

  const loadDetail = useCallback(async (opts?: { initial?: boolean }) => {
    if (!Number.isFinite(chatId) || chatId <= 0) {
      setError('Invalid chat_id in URL.');
      setLoading(false);
      return;
    }
    if (opts?.initial) {
      setLoading(true);
    }
    setError(null);
    try {
      const resp = await adminApi.getContact(chatId);
      setDetail(resp);
      setDraftTags(resp.contact.tags);
      setDraftExternalPeerId(resp.contact.external_peer_id ?? '');
      setDraftModeOverride(resp.contact.mode_override ?? '');
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to load contact');
    } finally {
      setLoading(false);
    }
  }, [chatId]);

  useEffect(() => {
    setDetail(null);
    setLiveTempAutonomy(null);
    void loadDetail({ initial: true });
  }, [loadDetail]);

  const handleLiveTempAutonomyChange = useCallback(
    (active: boolean, earliestDeadlineAt: string | null) => {
      setLiveTempAutonomy((prev) => {
        if (
          prev &&
          prev.chatId === chatId &&
          prev.active === active &&
          prev.earliestDeadlineAt === earliestDeadlineAt
        ) {
          return prev;
        }
        return { chatId, active, earliestDeadlineAt };
      });
    },
    [chatId],
  );

  const primaryNames = useMemo(
    () => (policies ? Object.keys(policies.primary_profiles).filter((k) => k !== 'untagged') : []),
    [policies],
  );
  const modifierNames = useMemo(
    () => (policies ? Object.keys(policies.modifiers) : []),
    [policies],
  );
  const modeOverrideOptions = useMemo<SelectOption[]>(() => {
    const modeMeta = policies?.schema.chat?.find((f) => f.field_path === 'mode');
    const enumValues = modeMeta?.enum_values ?? [];
    return [
      { value: '', label: 'Inherit from profile / modifiers' },
      ...enumValues.map((val) => ({ value: val, label: val })),
    ];
  }, [policies]);

  const identityDirty = useMemo(() => {
    if (!detail) return false;
    const origTags = detail.contact.tags;
    const tagsChanged =
      origTags.length !== draftTags.length || origTags.some((t, i) => t !== draftTags[i]);
    const peerChanged = (detail.contact.external_peer_id ?? '') !== draftExternalPeerId.trim();
    const modeChanged = (detail.contact.mode_override ?? '') !== draftModeOverride;
    return tagsChanged || peerChanged || modeChanged;
  }, [detail, draftTags, draftExternalPeerId, draftModeOverride]);

  const inheritedInstructions = useMemo(() => {
    if (!detail || !policies) return [];
    const groups: { source: string; lines: string[] }[] = [];
    const primaryScope = policies.primary_profiles[detail.provenance.primary_profile];
    const primaryInst = primaryScope?.fields.find((f) => f.field_path === 'instructions')?.effective_value;
    if (Array.isArray(primaryInst) && primaryInst.length > 0) {
      groups.push({
        source: `profile: ${detail.provenance.primary_profile}`,
        lines: primaryInst.map(String),
      });
    }
    for (const mod of detail.provenance.applied_modifiers) {
      const modScope = policies.modifiers[mod];
      const modInst = modScope?.fields.find((f) => f.field_path === 'instructions')?.effective_value;
      if (Array.isArray(modInst) && modInst.length > 0) {
        groups.push({
          source: `modifier: ${mod}`,
          lines: modInst.map(String),
        });
      }
    }
    return groups;
  }, [detail, policies]);

  const toggleTag = (tag: string) => {
    setIdentityError(null);
    setDraftTags((prev) =>
      prev.includes(tag) ? prev.filter((t) => t !== tag) : [...prev, tag],
    );
  };

  const handleSaveIdentity = async () => {
    if (!detail) return;
    setIdentitySaving(true);
    setIdentityError(null);
    try {
      const trimmedPeer = draftExternalPeerId.trim();
      const hadPeer = Boolean(detail.contact.external_peer_id);
      const hadMode = Boolean(detail.contact.mode_override);

      const updated = await adminApi.patchContact(chatId, {
        tags: draftTags,
        external_peer_id: trimmedPeer ? trimmedPeer : undefined,
        clear_external_peer_id: !trimmedPeer && hadPeer ? true : undefined,
        mode_override: draftModeOverride ? draftModeOverride : undefined,
        clear_mode_override: !draftModeOverride && hadMode ? true : undefined,
      });
      setDetail(updated);
      setDraftTags(updated.contact.tags);
      setDraftExternalPeerId(updated.contact.external_peer_id ?? '');
      setDraftModeOverride(updated.contact.mode_override ?? '');
      await onPoliciesRefresh();
    } catch (err) {
      setIdentityError(
        err instanceof AdminApiError ? err.message : 'Failed to save contact settings',
      );
    } finally {
      setIdentitySaving(false);
    }
  };

  const handlePause = async () => {
    setPauseBusy(true);
    setError(null);
    try {
      await adminApi.pauseContact(chatId, pauseReason);
      setLiveTempAutonomy(null);
      setPauseOpen(false);
      setPauseReason('');
      await loadDetail();
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to pause autonomy');
    } finally {
      setPauseBusy(false);
    }
  };

  const handleResume = async () => {
    setPauseBusy(true);
    setError(null);
    try {
      await adminApi.resumeContact(chatId);
      setLiveTempAutonomy(null);
      await loadDetail();
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to resume autonomy');
    } finally {
      setPauseBusy(false);
    }
  };

  if (loading && !detail) {
    return <div className="py-12 text-center text-xs text-[var(--ink-muted)]">Loading contact…</div>;
  }

  if (error || !detail) {
    return (
      <div className="space-y-4">
        <Button
          variant="ghost"
          size="sm"
          icon={<ArrowLeft className="w-4 h-4" />}
          onClick={() => navigate('/contacts')}
        >
          Back to Contacts
        </Button>
        <Banner tone="danger">{error ?? 'Contact not found.'}</Banner>
      </div>
    );
  }

  const { contact, provenance } = detail;
  // ADR 0022 §5: Preserve base policy_mode pill; overlay live temporary-autonomy state and earliest deadline tooltip when available.
  const scopedLiveTempAutonomy =
    liveTempAutonomy && liveTempAutonomy.chatId === contact.chat_id ? liveTempAutonomy : null;
  const tempAutonomyActive = scopedLiveTempAutonomy
    ? scopedLiveTempAutonomy.active
    : contact.temporary_autonomy_active;
  const tempAutonomyTitle = scopedLiveTempAutonomy?.earliestDeadlineAt
    ? `Base mode: ${contact.policy_mode} · temporary autonomy until ${formatShortTimestamp(scopedLiveTempAutonomy.earliestDeadlineAt)}`
    : `Base mode: ${contact.policy_mode} · temporary autonomy active`;

  return (
    <div className="space-y-5">
      {/* Header & Inheritance Breadcrumb */}
      <div className="flex flex-wrap items-start justify-between gap-4">
        <div className="space-y-1.5">
          <Button
            variant="ghost"
            size="sm"
            icon={<ArrowLeft className="w-3.5 h-3.5" />}
            onClick={() => navigate('/contacts')}
            className="-ml-2"
          >
            Contacts
          </Button>
          <div className="flex flex-wrap items-center gap-2.5">
            <h1 className="text-lg font-semibold tracking-tight">
              {contact.display_name || `Chat ${contact.chat_id}`}
            </h1>
            <span className="text-xs font-mono text-[var(--ink-muted)]">
              {contact.username ? `@${contact.username} · ` : ''}
              {contact.chat_id}
            </span>
            <Badge tone={contact.policy_mode === 'autonomous' ? 'ok' : 'accent'}>
              {contact.policy_mode}
            </Badge>
            {tempAutonomyActive ? (
              <Badge tone="warn" title={tempAutonomyTitle}>
                temp autonomous
              </Badge>
            ) : null}
            {contact.autonomy_paused ? <Badge tone="warn">Paused</Badge> : null}
          </div>
          <div className="flex flex-wrap items-center gap-1.5 text-xs text-[var(--ink-muted)]">
            <span>Inheritance:</span>
            <Badge tone="neutral">defaults</Badge>
            <span>→</span>
            <Badge tone="neutral">{provenance.primary_profile}</Badge>
            {provenance.applied_modifiers.map((m) => (
              <span key={m} className="inline-flex items-center gap-1.5">
                <span>→</span>
                <Badge tone="accent">{m}</Badge>
              </span>
            ))}
            <span>→</span>
            <Badge tone="override" mono>
              chat:{contact.chat_id}
            </Badge>
          </div>
        </div>

        <div className="flex items-center gap-2">
          <PauseResumeButton
            verbose
            paused={contact.autonomy_paused}
            loading={pauseBusy}
            onClick={() => {
              if (contact.autonomy_paused) {
                void handleResume();
              } else {
                setPauseOpen(true);
              }
            }}
          />
        </div>
      </div>

      <CollapsibleReveal open={Boolean(contact.autonomy_paused)}>
        {contact.autonomy_paused ? (
          <Banner tone="warn">
            <strong>Autonomy paused</strong>
            {contact.autonomy_paused_reason ? ` — ${contact.autonomy_paused_reason}` : ''}
            {contact.paused_at ? ` (since ${formatShortTimestamp(contact.paused_at)})` : ''}.
          </Banner>
        ) : null}
      </CollapsibleReveal>

      {/* Page-level underline tab bar (ADR 0007 §7, ADR 0008 §4, ADR 0009 §3) */}
      <UnderlineTabs
        options={CONTACT_TABS}
        value={activeTab}
        onChange={handleTabChange}
        ariaLabel="Contact detail views"
      />

      {activeTab === 'live' ? (
        <div role="tabpanel" aria-label="Live Monitor">
          <LiveMonitorTab
            chatId={contact.chat_id}
            onJumpToPrompt={() => handleTabChange('prompt')}
            onContactChanged={loadDetail}
            onLiveTempAutonomyChange={handleLiveTempAutonomyChange}
          />
        </div>
      ) : activeTab === 'prompt' ? (
        <div role="tabpanel" aria-label="Prompt Inspector">
          <PromptInspectorTab chatId={contact.chat_id} />
        </div>
      ) : activeTab === 'style' ? (
        <div role="tabpanel" aria-label="Style Profile">
          <StyleProfileTierPanel
            key={`style:chat:${contact.chat_id}`}
            scopeType="chat"
            scopeKey={String(contact.chat_id)}
            scopeLabel={contact.display_name || `Chat ${contact.chat_id}`}
            fields={provenance.fields}
            chatScopeOverrides={policies?.chat_overrides[String(contact.chat_id)] ?? null}
            defaultsFields={policies?.defaults.fields}
            onSaved={async () => {
              await Promise.all([onPoliciesRefresh(), loadDetail()]);
            }}
            onOpenCuratorSettings={() => navigate('/defaults?tab=style')}
            onEditColdStartNotes={() =>
              navigate(`/contacts/${contact.chat_id}?tab=policy&section=persona`)
            }
          >
            <StyleProfileTab chatId={contact.chat_id} />
          </StyleProfileTierPanel>
        </div>
      ) : activeTab === 'pacing' ? (
        <div role="tabpanel" aria-label="Pacing Workbench">
          <PacingWorkbench
            key={`pacing:chat:${contact.chat_id}`}
            scopeType="chat"
            scopeKey={String(contact.chat_id)}
            title={`Pacing Workbench: ${contact.display_name || `Chat ${contact.chat_id}`}`}
            subtitle="Calibrate per-contact cold pickup and optional engagement overrides against this chat's clean human history."
            fields={provenance.fields}
            defaultsFields={policies?.defaults.fields}
            onSaved={async () => {
              await Promise.all([onPoliciesRefresh(), loadDetail()]);
            }}
          />
        </div>
      ) : (
        <div role="tabpanel" aria-label="Policy & Identity" className="space-y-5">
      {/* Identity & Assignment Card */}
      <Card>
        <CardHeader
          title="Identity, Tags & Mode Override"
          description="Committed atomically across chat_settings and chat policy_overrides."
        />
        <CardBody>
          <CollapsibleReveal open={Boolean(identityError)} innerClassName="pb-4">
            {identityError ? <Banner tone="danger">{identityError}</Banner> : null}
          </CollapsibleReveal>

          <div className="space-y-4">
          <div className="space-y-2">
            <div className="text-xs font-medium text-[var(--ink-primary)]">Primary Profile Tags</div>
            <div className="flex flex-wrap gap-1.5">
              {primaryNames.map((name) => (
                <Chip
                  key={name}
                  selected={draftTags.includes(name)}
                  onClick={() => toggleTag(name)}
                >
                  {name}
                </Chip>
              ))}
            </div>
          </div>

          <div className="space-y-2">
            <div className="text-xs font-medium text-[var(--ink-primary)]">Modifier Tags</div>
            <div className="flex flex-wrap gap-1.5">
              {modifierNames.map((name) => (
                <Chip
                  key={name}
                  selected={draftTags.includes(name)}
                  onClick={() => toggleTag(name)}
                >
                  {name}
                </Chip>
              ))}
            </div>
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-2 gap-4 pt-2 border-t border-[var(--border-subtle)]">
            <div className="space-y-1.5">
              <label
                htmlFor="contact-mode-override"
                className="block text-xs font-medium text-[var(--ink-primary)]"
              >
                Per-Chat Mode Override
              </label>
              <Select
                id="contact-mode-override"
                ariaLabel="Per-Chat Mode Override"
                value={draftModeOverride}
                options={modeOverrideOptions}
                onChange={(next) => {
                  setIdentityError(null);
                  setDraftModeOverride(next);
                }}
                className="w-full"
              />
            </div>

            <div className="space-y-1.5">
              <label
                htmlFor="contact-external-peer"
                className="block text-xs font-medium text-[var(--ink-primary)]"
              >
                External Peer ID (Honcho)
              </label>
              <TextInput
                id="contact-external-peer"
                mono
                value={draftExternalPeerId}
                onChange={(e) => {
                  setIdentityError(null);
                  setDraftExternalPeerId(e.target.value);
                }}
                placeholder={
                  detail.default_honcho_peer_id
                    ? `Default: ${detail.default_honcho_peer_id}`
                    : 'Optional stable Honcho peer ID'
                }
              />
              {detail.effective_honcho_peer_id ? (
                <p className="text-[11px] text-[var(--ink-muted)]">
                  Effective Honcho peer ID:{' '}
                  <code className="font-mono text-[var(--ink-secondary)]">
                    {detail.effective_honcho_peer_id}
                  </code>
                  {!contact.external_peer_id ? ' (default)' : ''}
                </p>
              ) : null}
            </div>
          </div>

          </div>

          <CollapsibleReveal open={identityDirty} innerClassName="pt-4">
            <div className="flex items-center justify-end gap-2 pt-3 border-t border-[var(--border-subtle)]">
              <Button
                variant="ghost"
                size="sm"
                disabled={!identityDirty || identitySaving}
                onClick={() => {
                  setDraftTags(contact.tags);
                  setDraftExternalPeerId(contact.external_peer_id ?? '');
                  setDraftModeOverride(contact.mode_override ?? '');
                  setIdentityError(null);
                }}
              >
                Discard
              </Button>
              <Button
                variant="primary"
                size="sm"
                disabled={!identityDirty}
                loading={identitySaving}
                onClick={handleSaveIdentity}
              >
                Save Identity
              </Button>
            </div>
          </CollapsibleReveal>
        </CardBody>
      </Card>

      {/* Tier 3 Per-Chat Policy Overrides */}
      {policies ? (
        <PolicyScopeEditor
          key={`chat:${contact.chat_id}`}
          scopeType="chat"
          scopeKey={String(contact.chat_id)}
          title="Resolved Policy & Per-Chat Overrides"
          subtitle="Shows the effective resolved value for every field. Saving creates a sparse chat-level SQLite override."
          fields={provenance.fields}
          chatScopeOverrides={policies.chat_overrides[String(contact.chat_id)] ?? null}
          schema={policies.schema.chat ?? []}
          toolpacks={policies.toolpacks}
          inheritedInstructions={inheritedInstructions}
          onSaved={async () => {
            await Promise.all([onPoliciesRefresh(), loadDetail()]);
          }}
        />
      ) : null}
        </div>
      )}

      <Modal
        open={pauseOpen}
        onClose={() => setPauseOpen(false)}
        title={`Pause autonomy for ${contact.display_name || contact.chat_id}?`}
        description="Cancels pending Envoy wakes and outbound tg-cadence jobs until resumed."
        footer={
          <>
            <Button variant="ghost" size="sm" onClick={() => setPauseOpen(false)}>
              Cancel
            </Button>
            <Button variant="primary" size="sm" loading={pauseBusy} onClick={handlePause}>
              Pause Autonomy
            </Button>
          </>
        }
      >
        <div className="space-y-1.5">
          <label
            htmlFor="detail-pause-reason"
            className="block text-xs font-medium text-[var(--ink-primary)]"
          >
            Reason (optional)
          </label>
          <TextInput
            id="detail-pause-reason"
            value={pauseReason}
            onChange={(e) => setPauseReason(e.target.value)}
            placeholder='e.g. stepping in personally (defaults to "Paused by admin")'
          />
        </div>
      </Modal>
    </div>
  );
}
