import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react';
import { ChevronDown, ChevronRight, FileText, RotateCcw } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { formatShortTimestamp } from '../../api/policySections';
import type { OwnerProfileResponse } from '../../api/types';
import { ConfirmDialog } from '../../ui/composites';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  Checkbox,
  CollapsibleReveal,
  SubtlePanel,
  TextArea,
} from '../../ui/primitives';

/**
 * Script-aware Block 1 token estimator mirroring Envoy's Java TokenEstimator (ADR 0003 §1):
 * ASCII ~0.25 tok/char, Cyrillic ~0.50 tok/char, CJK/emoji ~1.0 tok/codepoint,
 * punctuation/newlines ~0.50 tok/char.
 */
export function estimateOwnerProfileTokens(text: string): number {
  const trimmed = text.trim();
  if (!trimmed) return 0;
  let units = 0;
  for (const ch of trimmed) {
    const cp = ch.codePointAt(0) ?? 0;
    if (ch === '\n' || ch === '\r') {
      units += 0.5;
    } else if (cp >= 0x0400 && cp <= 0x04ff) {
      units += 0.5;
    } else if (
      (cp >= 0x4e00 && cp <= 0x9fff) ||
      (cp >= 0x3040 && cp <= 0x30ff) ||
      (cp >= 0xac00 && cp <= 0xd7af) ||
      cp >= 0x1f000
    ) {
      units += 1.0;
    } else if (cp <= 0x7f) {
      units += /[a-zA-Z0-9\s]/.test(ch) ? 0.25 : 0.5;
    } else {
      units += 0.5;
    }
  }
  return Math.max(1, Math.ceil(units));
}

export interface OwnerProfilePageProps {
  onRefresh: () => Promise<void>;
}

/**
 * Dashboard Owner Profile Editor (ADR 0019 §2, §5): edits the SQLite `config_overrides`
 * override layered atop read-only `config/owner-profile.md` with opt-in Block 1 cache eviction.
 */
export function OwnerProfilePage({ onRefresh }: OwnerProfilePageProps) {
  const [profile, setProfile] = useState<OwnerProfileResponse | null>(null);
  const [draft, setDraft] = useState('');
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);

  const [evictOnSave, setEvictOnSave] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);

  const [baselineOpen, setBaselineOpen] = useState(false);
  const [resetDialogOpen, setResetDialogOpen] = useState(false);
  const [evictOnReset, setEvictOnReset] = useState(false);
  const [resetting, setResetting] = useState(false);

  const [feedback, setFeedback] = useState<{ tone: 'ok' | 'danger'; message: string } | null>(null);

  const saveEvictId = useId();
  const resetEvictId = useId();
  const sentinelRef = useRef<HTMLDivElement>(null);
  const [stuck, setStuck] = useState(false);

  const loadProfile = useCallback(async () => {
    setLoading(true);
    setLoadError(null);
    try {
      const res = await adminApi.getOwnerProfile();
      setProfile(res);
      setDraft(res.effective_content);
    } catch (err) {
      setLoadError(err instanceof AdminApiError ? err.message : 'Failed to load owner profile');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadProfile();
  }, [loadProfile]);

  useEffect(() => {
    if (feedback?.tone !== 'ok') return;
    const timer = window.setTimeout(() => setFeedback(null), 5000);
    return () => window.clearTimeout(timer);
  }, [feedback]);

  const isDirty = profile !== null && draft !== profile.effective_content;

  useEffect(() => {
    const sentinel = sentinelRef.current;
    if (!sentinel || typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(
      (entries) => {
        const entry = entries[0];
        if (entry) {
          setStuck(!entry.isIntersecting);
        }
      },
      { threshold: 0.99 },
    );
    observer.observe(sentinel);
    return () => observer.disconnect();
  }, [isDirty]);

  const liveEstimatedTokens = useMemo(() => {
    if (!profile) return 0;
    if (!isDirty) return profile.estimated_tokens;
    return estimateOwnerProfileTokens(draft);
  }, [profile, isDirty, draft]);

  const tokenDelta = profile ? liveEstimatedTokens - profile.estimated_tokens : 0;

  const handleSave = async () => {
    setSaving(true);
    setSaveError(null);
    setFeedback(null);
    try {
      const updated = await adminApi.updateOwnerProfile(draft, evictOnSave);
      setProfile(updated);
      setDraft(updated.effective_content);
      setEvictOnSave(false);
      const evictionNote =
        updated.evicted_sessions > 0
          ? `Evicted ${updated.evicted_sessions} active cache session${updated.evicted_sessions === 1 ? '' : 's'} immediately.`
          : 'Will take effect on each chat’s next cold wake.';
      setFeedback({
        tone: 'ok',
        message: `Owner profile override saved. ${evictionNote}`,
      });
      await onRefresh();
    } catch (err) {
      setSaveError(err instanceof AdminApiError ? err.message : 'Failed to save owner profile');
    } finally {
      setSaving(false);
    }
  };

  const handleReset = async () => {
    setResetting(true);
    setSaveError(null);
    setFeedback(null);
    try {
      const updated = await adminApi.resetOwnerProfile(evictOnReset);
      setProfile(updated);
      setDraft(updated.effective_content);
      setResetDialogOpen(false);
      setEvictOnReset(false);
      const evictionNote =
        updated.evicted_sessions > 0
          ? `Evicted ${updated.evicted_sessions} active cache session${updated.evicted_sessions === 1 ? '' : 's'}.`
          : 'Restored baseline will apply on each chat’s next cold wake.';
      setFeedback({
        tone: 'ok',
        message: `Reset to ${updated.baseline_exists ? 'config/owner-profile.md baseline' : 'empty baseline'}. ${evictionNote}`,
      });
      await onRefresh();
    } catch (err) {
      setSaveError(err instanceof AdminApiError ? err.message : 'Failed to reset owner profile');
      setResetDialogOpen(false);
    } finally {
      setResetting(false);
    }
  };

  const handleDiscard = () => {
    if (!profile) return;
    setDraft(profile.effective_content);
    setEvictOnSave(false);
    setSaveError(null);
  };

  if (loading) {
    return (
      <div className="py-12 text-center text-xs text-[var(--ink-muted)]">
        Loading owner profile…
      </div>
    );
  }

  if (loadError || !profile) {
    return (
      <div className="space-y-3">
        <Banner tone="danger">{loadError ?? 'Owner profile unavailable.'}</Banner>
        <Button variant="secondary" size="sm" onClick={() => void loadProfile()}>
          Retry
        </Button>
      </div>
    );
  }

  const provenanceBadge = profile.overridden
    ? {
        label: `SQLite override${profile.updated_by ? ` · ${profile.updated_by}` : ''}`,
        tone: 'override' as const,
        title: profile.updated_at
          ? `Updated ${formatShortTimestamp(profile.updated_at)}`
          : undefined,
      }
    : profile.source === 'file'
      ? {
          label: 'file · config/owner-profile.md',
          tone: 'neutral' as const,
          title: 'Loaded from read-only host config/owner-profile.md',
        }
      : {
          label: 'empty · unset',
          tone: 'neutral' as const,
          title: 'No SQLite override or non-blank disk file configured',
        };

  const activeSessions = profile.active_cache_sessions;

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <h1 className="text-lg font-semibold tracking-tight">Owner Profile</h1>
            <Badge tone={provenanceBadge.tone} title={provenanceBadge.title}>
              {provenanceBadge.label}
            </Badge>
          </div>
          <p className="text-xs text-[var(--ink-muted)] max-w-2xl leading-relaxed">
            Shared static Block 1 public bio and global communication/escalation boundaries
            prepended to every dialog. Edits persist in SQLite{' '}
            <code className="font-mono">config_overrides</code> while keeping{' '}
            <code className="font-mono">/app/config/owner-profile.md</code> read-only as the host
            baseline.
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <Badge tone="neutral" mono title="Estimated Block 1 Owner Profile token footprint">
            ~{liveEstimatedTokens} tok
            {isDirty && tokenDelta !== 0
              ? ` (${tokenDelta > 0 ? `+${tokenDelta}` : tokenDelta})`
              : ''}
          </Badge>
          <Badge
            tone={activeSessions > 0 ? 'accent' : 'neutral'}
            mono
            title="Warm per-chat CacheSessions currently pinning the previous Block 1 prefix"
          >
            {activeSessions} active session{activeSessions === 1 ? '' : 's'}
          </Badge>
          {profile.overridden ? (
            <Button
              variant="danger-soft"
              size="sm"
              disabled={saving || resetting}
              icon={<RotateCcw className="w-3.5 h-3.5" />}
              onClick={() => {
                setEvictOnReset(false);
                setResetDialogOpen(true);
              }}
            >
              Reset to Baseline
            </Button>
          ) : null}
        </div>
      </div>

      <CollapsibleReveal open={Boolean(feedback)}>
        {feedback ? (
          <Banner
            tone={feedback.tone}
            onDismiss={() => setFeedback(null)}
            dismissLabel="Dismiss owner profile notification"
          >
            {feedback.message}
          </Banner>
        ) : null}
      </CollapsibleReveal>

      <Card>
        <CardHeader
          title="Block 1 Markdown Content"
          description="Keep strictly public-safe facts and universal boundaries here. Never put secrets, private Hermes notes, or contact-specific instructions in Block 1."
          actions={
            profile.baseline_exists && draft !== profile.baseline_content ? (
              <Button
                variant="ghost"
                size="sm"
                disabled={saving}
                onClick={() => setDraft(profile.baseline_content)}
              >
                Copy from File Baseline
              </Button>
            ) : null
          }
        />
        <CardBody className="space-y-4">
          <TextArea
            aria-label="Owner profile markdown content"
            rows={16}
            disabled={saving || resetting}
            value={draft}
            onChange={(e) => {
              setSaveError(null);
              setDraft(e.target.value);
            }}
            placeholder={
              '## Public Identity\n- Name: ...\n- Location / Timezone: ...\n\n## Global Escalation & Communication Boundaries\n- Never commit to financial transfers, loans, or binding deadlines; escalate instead.'
            }
            className="w-full font-mono text-xs leading-relaxed"
          />

          <div className="border-t border-[var(--border-subtle)] pt-3">
            <button
              type="button"
              onClick={() => setBaselineOpen((v) => !v)}
              aria-expanded={baselineOpen}
              className="inline-flex items-center gap-1.5 text-xs font-medium text-[var(--ink-muted)] hover:text-[var(--ink-primary)] transition-colors cursor-pointer"
            >
              {baselineOpen ? (
                <ChevronDown className="w-3.5 h-3.5" />
              ) : (
                <ChevronRight className="w-3.5 h-3.5" />
              )}
              <FileText className="w-3.5 h-3.5" />
              <span>
                Host file baseline (<code className="font-mono">config/owner-profile.md</code>)
              </span>
              <Badge tone="neutral">{profile.baseline_exists ? 'present' : 'absent'}</Badge>
            </button>

            <CollapsibleReveal open={baselineOpen} innerClassName="pt-3">
              {profile.baseline_exists ? (
                <SubtlePanel className="p-3.5">
                  <pre className="text-xs font-mono text-[var(--ink-primary)] whitespace-pre-wrap break-words leading-relaxed">
                    {profile.baseline_content || '(empty file)'}
                  </pre>
                </SubtlePanel>
              ) : (
                <SubtlePanel className="p-3.5 text-xs text-[var(--ink-muted)]">
                  No <code className="font-mono">config/owner-profile.md</code> file is currently
                  present on disk. Saving here stores an override in SQLite{' '}
                  <code className="font-mono">config_overrides</code>; resetting returns Block 1 to
                  empty.
                </SubtlePanel>
              )}
            </CollapsibleReveal>
          </div>
        </CardBody>
      </Card>

      {(isDirty || saveError) && (
        <>
          <div className="sticky bottom-4 z-30 mt-6 space-y-2">
            {saveError ? <Banner tone="danger">{saveError}</Banner> : null}
            {isDirty ? (
              <div
                data-stuck={stuck}
                className={[
                  'envoy-bar-pop flex flex-wrap items-center justify-between gap-3 px-4 py-3',
                  'rounded-[var(--radius-card)] bg-[var(--surface-card)] border transition-[box-shadow,border-color] duration-200',
                  stuck
                    ? 'border-[var(--accent)]/60 shadow-[var(--shadow-stuck)]'
                    : 'border-[var(--border-strong)] shadow-none',
                ].join(' ')}
              >
                <div className="space-y-1">
                  <label
                    htmlFor={saveEvictId}
                    className="inline-flex items-center gap-2 text-xs font-medium text-[var(--ink-primary)] cursor-pointer select-none"
                  >
                    <Checkbox
                      id={saveEvictId}
                      checked={evictOnSave}
                      disabled={saving}
                      onChange={setEvictOnSave}
                    />
                    <span>
                      Also evict {activeSessions} active cache session
                      {activeSessions === 1 ? '' : 's'} now
                    </span>
                  </label>
                  <p className="text-[11px] text-[var(--ink-muted)] pl-6">
                    Unchecked applies on each chat’s next cold wake; checking forces a one-time
                    Block 1–3 prompt-cache rewrite across warm chats.
                  </p>
                </div>

                <div className="flex items-center gap-2">
                  <Button variant="ghost" size="sm" disabled={saving} onClick={handleDiscard}>
                    Discard
                  </Button>
                  <Button variant="primary" size="sm" loading={saving} onClick={handleSave}>
                    Save Override
                  </Button>
                </div>
              </div>
            ) : null}
          </div>
          <div ref={sentinelRef} aria-hidden="true" className="h-px w-full" />
        </>
      )}

      <ConfirmDialog
        open={resetDialogOpen}
        title="Reset Owner Profile to file baseline?"
        description={
          <div className="space-y-3">
            <p>
              This removes the SQLite <code className="font-mono">owner_profile</code> override and
              restores{' '}
              {profile.baseline_exists ? (
                <>
                  the read-only <code className="font-mono">config/owner-profile.md</code> file
                  baseline
                </>
              ) : (
                'an empty Block 1 owner profile (no disk file is mounted)'
              )}
              .
            </p>
            <label
              htmlFor={resetEvictId}
              className="inline-flex items-center gap-2 text-xs font-medium text-[var(--ink-primary)] cursor-pointer select-none"
            >
              <Checkbox
                id={resetEvictId}
                checked={evictOnReset}
                disabled={resetting}
                onChange={setEvictOnReset}
              />
              <span>
                Also evict {activeSessions} active cache session
                {activeSessions === 1 ? '' : 's'} now
              </span>
            </label>
          </div>
        }
        confirmLabel="Reset to Baseline"
        loading={resetting}
        onCancel={() => setResetDialogOpen(false)}
        onConfirm={handleReset}
      />
    </div>
  );
}
