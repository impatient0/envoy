import { useCallback, useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Activity, ChevronRight, Clock, FileEdit } from 'lucide-react';
import { adminApi } from '../../api/client';
import { formatShortTimestamp } from '../../api/policySections';
import type {
  AdminStatusResponse,
  GlobalLiveSummaryResponse,
  PoliciesOverviewResponse,
} from '../../api/types';
import { useVisibilityInterval } from '../../hooks/useVisibilityInterval';
import { Badge, Button, Card, CardBody, CardHeader, SubtlePanel } from '../../ui/primitives';
import { formatCountdown, formatLiveState, resolveClampCause } from '../live/liveFormatters';

const SUMMARY_POLL_MS = 5000;
type DrilldownSection = 'actors' | 'wakes' | 'drafts' | null;

function countOverrides(
  map: Record<string, { fields: { overridden: boolean }[] }> | undefined,
): number {
  if (!map) return 0;
  let total = 0;
  for (const s of Object.values(map)) {
    total += s.fields.filter((f) => f.overridden).length;
  }
  return total;
}

export function OverviewPage({
  status,
  policies,
}: {
  status: AdminStatusResponse | null;
  policies: PoliciesOverviewResponse | null;
}) {
  const navigate = useNavigate();
  const [liveSummary, setLiveSummary] = useState<GlobalLiveSummaryResponse | null>(null);
  const [openDrilldown, setOpenDrilldown] = useState<DrilldownSection>(null);

  const loadLiveSummary = useCallback(async () => {
    try {
      const resp = await adminApi.getLiveSummary();
      setLiveSummary(resp);
    } catch {
      // Best-effort Envoy-local drill-down; Overview still renders static status snapshot.
    }
  }, []);

  useEffect(() => {
    void loadLiveSummary();
  }, [loadLiveSummary]);

  useVisibilityInterval(loadLiveSummary, SUMMARY_POLL_MS, true);

  if (!status || !policies) {
    return (
      <div className="py-12 text-center text-xs text-[var(--ink-muted)]">
        Loading operational snapshot…
      </div>
    );
  }

  const t = status.telemetry_24h;
  const cachePct = Math.round(t.cache_hit_ratio * 1000) / 10;

  const defaultsOverrides = policies.defaults.fields.filter((f) => f.overridden).length;
  const profileOverrides = countOverrides(policies.primary_profiles);
  const modifierOverrides = countOverrides(policies.modifiers);
  const chatOverrides = countOverrides(policies.chat_overrides);

  const activeChats = liveSummary?.active_chats ?? [];
  const pendingWakes = liveSummary?.pending_wakes ?? [];
  const pendingDrafts = liveSummary?.pending_drafts ?? [];

  const kpis: {
    label: string;
    value: number;
    drilldown?: DrilldownSection;
  }[] = [
    {
      label: 'Active Dialog Actors',
      value: liveSummary
        ? activeChats.filter((c) => c.active_turn).length
        : status.active_dialog_actors,
      drilldown: 'actors',
    },
    { label: 'Active Cache Sessions', value: status.active_cache_sessions },
    {
      label: 'Pending Wakes',
      value: liveSummary ? pendingWakes.length : status.pending_wakes,
      drilldown: 'wakes',
    },
    {
      label: 'Pending Shadow Drafts',
      value: liveSummary ? pendingDrafts.length : status.pending_shadow_drafts,
      drilldown: 'drafts',
    },
    { label: 'Active Missions', value: status.active_missions },
  ];

  return (
    <div className="space-y-5">
      <div className="space-y-1">
        <h1 className="text-lg font-semibold tracking-tight">Operational Overview</h1>
        <p className="text-xs text-[var(--ink-muted)]">
          Live Envoy runtime counters, 24-hour prompt-cache telemetry, and active 3-tier policy
          overrides.
        </p>
      </div>

      {/* Runtime KPIs (clickable drill-downs for live activity; ADR 0009 §3) */}
      <div className="grid grid-cols-2 sm:grid-cols-3 xl:grid-cols-5 gap-3">
        {kpis.map((item) => {
          const clickable = item.drilldown !== undefined;
          const selected = clickable && openDrilldown === item.drilldown;
          return (
            <Card
              key={item.label}
              className={
                clickable
                  ? `transition-colors ${
                      selected
                        ? 'border-[var(--accent)] ring-1 ring-[var(--accent)]'
                        : 'hover:border-[var(--border-strong)]'
                    }`
                  : undefined
              }
            >
              {clickable ? (
                <button
                  type="button"
                  aria-expanded={selected}
                  onClick={() =>
                    setOpenDrilldown((prev) => (prev === item.drilldown ? null : item.drilldown!))
                  }
                  className="w-full text-left p-4 space-y-1 cursor-pointer"
                >
                  <div className="flex items-center justify-between gap-1 text-xs text-[var(--ink-muted)]">
                    <span>{item.label}</span>
                    <ChevronRight
                      className={`w-3.5 h-3.5 transition-transform ${selected ? 'rotate-90' : ''}`}
                    />
                  </div>
                  <div className="text-2xl font-semibold font-mono tabular-nums text-[var(--ink-primary)]">
                    {item.value}
                  </div>
                </button>
              ) : (
                <CardBody className="p-4 space-y-1">
                  <div className="text-xs text-[var(--ink-muted)]">{item.label}</div>
                  <div className="text-2xl font-semibold font-mono tabular-nums text-[var(--ink-primary)]">
                    {item.value}
                  </div>
                </CardBody>
              )}
            </Card>
          );
        })}
      </div>

      {/* Live Activity Drill-Down Panel */}
      {openDrilldown !== null ? (
        <Card>
          <CardHeader
            title={
              openDrilldown === 'actors'
                ? 'Live Active Chats'
                : openDrilldown === 'wakes'
                  ? 'Pending Scheduled Wakes'
                  : 'Pending Shadow Drafts'
            }
            description="Served from Envoy-local state (/admin/api/live/summary) with zero connector fan-out."
            actions={
              <Button variant="ghost" size="sm" onClick={() => setOpenDrilldown(null)}>
                Close
              </Button>
            }
          />
          <CardBody className="space-y-2">
            {openDrilldown === 'actors' ? (
              activeChats.length === 0 ? (
                <div className="text-xs text-[var(--ink-muted)]">No active chats right now.</div>
              ) : (
                activeChats.map((c) => {
                  const st = formatLiveState(c.state, c.active_phase, c.next_pending_wake_at);
                  return (
                    <button
                      key={c.chat_id}
                      type="button"
                      onClick={() => navigate(`/contacts/${c.chat_id}?tab=live`)}
                      className="w-full text-left rounded-md border border-[var(--border-subtle)] bg-[var(--surface-subtle)]/60 hover:bg-[var(--surface-subtle)] px-3 py-2 flex flex-wrap items-center justify-between gap-2 cursor-pointer transition-colors"
                    >
                      <div className="flex flex-wrap items-center gap-2">
                        <Activity className="w-3.5 h-3.5 text-[var(--ink-muted)]" />
                        <span className="text-xs font-mono font-semibold text-[var(--ink-primary)]">
                          Chat {c.chat_id}
                        </span>
                        <Badge tone={st.tone}>{st.label}</Badge>
                        {c.focus > 0.05 ? (
                          <Badge tone="neutral" mono>
                            Focus {c.focus.toFixed(2)}
                          </Badge>
                        ) : null}
                      </div>
                      <span className="text-xs text-[var(--accent)] inline-flex items-center gap-1">
                        Open Live Monitor <ChevronRight className="w-3.5 h-3.5" />
                      </span>
                    </button>
                  );
                })
              )
            ) : openDrilldown === 'wakes' ? (
              pendingWakes.length === 0 ? (
                <div className="text-xs text-[var(--ink-muted)]">No pending scheduled wakes.</div>
              ) : (
                pendingWakes.map((w, idx) => {
                  const clamp = resolveClampCause(w);
                  return (
                    <button
                      key={w.id ?? idx}
                      type="button"
                      onClick={() => navigate(`/contacts/${w.chat_id}?tab=live`)}
                      className="w-full text-left rounded-md border border-[var(--border-subtle)] bg-[var(--surface-subtle)]/60 hover:bg-[var(--surface-subtle)] px-3 py-2 flex flex-wrap items-center justify-between gap-2 cursor-pointer transition-colors"
                    >
                      <div className="flex flex-wrap items-center gap-2">
                        <Clock className="w-3.5 h-3.5 text-[var(--ink-muted)]" />
                        <span className="text-xs font-mono font-semibold text-[var(--ink-primary)]">
                          Chat {w.chat_id}
                        </span>
                        <Badge tone={clamp ? 'warn' : 'accent'}>
                          {clamp ? clamp.label : w.urgency}
                        </Badge>
                        <span className="text-xs font-mono text-[var(--ink-muted)]">
                          {formatCountdown(w.wake_at) ?? formatShortTimestamp(w.wake_at)} ({w.reason})
                        </span>
                      </div>
                      <span className="text-xs text-[var(--accent)] inline-flex items-center gap-1">
                        Open Live Monitor <ChevronRight className="w-3.5 h-3.5" />
                      </span>
                    </button>
                  );
                })
              )
            ) : pendingDrafts.length === 0 ? (
              <div className="text-xs text-[var(--ink-muted)]">No pending shadow drafts.</div>
            ) : (
              pendingDrafts.map((d) => (
                <button
                  key={d.draft_id}
                  type="button"
                  onClick={() => navigate(`/contacts/${d.chat_id}?tab=live`)}
                  className="w-full text-left rounded-md border border-[var(--border-subtle)] bg-[var(--surface-subtle)]/60 hover:bg-[var(--surface-subtle)] px-3 py-2 flex flex-wrap items-center justify-between gap-2 cursor-pointer transition-colors"
                >
                  <div className="flex flex-wrap items-center gap-2 min-w-0">
                    <FileEdit className="w-3.5 h-3.5 text-[var(--ink-muted)] shrink-0" />
                    <span className="text-xs font-mono font-semibold text-[var(--ink-primary)]">
                      Chat {d.chat_id}
                    </span>
                    <Badge tone="override" mono>
                      {d.bubbles.length} bubble{d.bubbles.length === 1 ? '' : 's'}
                    </Badge>
                    <span className="text-xs text-[var(--ink-muted)] truncate max-w-md">
                      {d.bubbles[0] ?? d.notes ?? d.draft_id}
                    </span>
                  </div>
                  <span className="text-xs text-[var(--accent)] inline-flex items-center gap-1 shrink-0">
                    Review Draft <ChevronRight className="w-3.5 h-3.5" />
                  </span>
                </button>
              ))
            )}
          </CardBody>
        </Card>
      ) : null}

      <div className="grid grid-cols-1 lg:grid-cols-2 gap-5">
        {/* 24h Telemetry */}
        <Card>
          <CardHeader
            title="24-Hour LLM & Cache Telemetry"
            description={`${t.turn_count.toLocaleString()} turns completed in the last 24 hours`}
            actions={<Badge tone="ok" mono>{cachePct}% cache hit</Badge>}
          />
          <CardBody className="space-y-4">
            <div className="space-y-1.5">
              <div className="flex justify-between text-xs">
                <span className="text-[var(--ink-muted)]">Prompt Cache Hit Ratio</span>
                <span className="font-mono font-medium">{cachePct}%</span>
              </div>
              <div className="h-2.5 w-full rounded-full overflow-hidden bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
                <div
                  className="h-full rounded-full bg-[var(--accent)] transition-all"
                  style={{ width: `${Math.min(100, Math.max(0, cachePct))}%` }}
                />
              </div>
            </div>

            <div className="grid grid-cols-2 gap-2.5 text-xs">
              <SubtlePanel className="p-3 space-y-0.5">
                <div className="text-[var(--ink-muted)]">Cache Read Tokens</div>
                <div className="font-mono font-semibold text-sm">
                  {t.cache_read_input_tokens.toLocaleString()}
                </div>
              </SubtlePanel>
              <SubtlePanel className="p-3 space-y-0.5">
                <div className="text-[var(--ink-muted)]">Cache Creation Tokens</div>
                <div className="font-mono font-semibold text-sm">
                  {t.cache_creation_input_tokens.toLocaleString()}
                </div>
              </SubtlePanel>
              <SubtlePanel className="p-3 space-y-0.5">
                <div className="text-[var(--ink-muted)]">Input / Output / Reasoning</div>
                <div className="font-mono text-xs">
                  {t.input_tokens.toLocaleString()} / {t.output_tokens.toLocaleString()} /{' '}
                  {t.reasoning_tokens.toLocaleString()}
                </div>
              </SubtlePanel>
              <SubtlePanel className="p-3 space-y-0.5">
                <div className="text-[var(--ink-muted)]">24h Spend</div>
                <div className="font-mono font-semibold text-sm">
                  ${t.cost_usd.toFixed(4)}
                  {t.cost_rub > 0 ? ` · ₽${t.cost_rub.toFixed(2)}` : ''}
                </div>
              </SubtlePanel>
            </div>
          </CardBody>
        </Card>

        {/* 3-Tier Policy Overrides Summary */}
        <Card>
          <CardHeader
            title="3-Tier Policy Overrides"
            description="Sparse SQLite overrides layered atop read-only config/policies.yaml"
            actions={
              <Badge tone={status.policy_overrides_count > 0 ? 'override' : 'neutral'} mono>
                {status.policy_overrides_count} active
              </Badge>
            }
          />
          <CardBody className="space-y-3">
            {[
              {
                tier: 'Global Defaults',
                count: defaultsOverrides,
                detail: 'Global safety, focus pacing, classifier, and budget defaults',
                to: '/defaults',
              },
              {
                tier: 'Primary Profiles',
                count: profileOverrides,
                detail: `${Object.keys(policies.primary_profiles).length} profiles (${Object.keys(policies.primary_profiles).join(', ')})`,
                to: '/profiles',
              },
              {
                tier: 'Composable Modifiers',
                count: modifierOverrides,
                detail: `${Object.keys(policies.modifiers).length} modifiers (${Object.keys(policies.modifiers).join(', ')})`,
                to: '/modifiers',
              },
              {
                tier: 'Per-Chat Overrides',
                count: chatOverrides,
                detail: `${Object.keys(policies.chat_overrides).length} chats with active overrides`,
                to: '/contacts',
              },
            ].map((row) => (
              <div
                key={row.tier}
                className="flex flex-wrap items-center justify-between gap-3 p-3 rounded-[var(--radius-panel)] bg-[var(--surface-subtle)] border border-[var(--border-subtle)]"
              >
                <div className="space-y-0.5 min-w-0">
                  <div className="flex items-center gap-2">
                    <span className="text-xs font-semibold text-[var(--ink-primary)]">
                      {row.tier}
                    </span>
                    <Badge tone={row.count > 0 ? 'override' : 'neutral'}>{row.count}</Badge>
                  </div>
                  <div className="text-xs text-[var(--ink-muted)] truncate">{row.detail}</div>
                </div>
                <Button variant="secondary" size="sm" onClick={() => navigate(row.to)}>
                  Open
                </Button>
              </div>
            ))}
          </CardBody>
        </Card>
      </div>
    </div>
  );
}
