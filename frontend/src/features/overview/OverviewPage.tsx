import { useNavigate } from 'react-router-dom';
import type { AdminStatusResponse, PoliciesOverviewResponse } from '../../api/types';
import { Badge, Button, Card, CardBody, CardHeader, SubtlePanel } from '../../ui/primitives';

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

  const kpis = [
    { label: 'Active Dialog Actors', value: status.active_dialog_actors },
    { label: 'Active Cache Sessions', value: status.active_cache_sessions },
    { label: 'Pending Wakes', value: status.pending_wakes },
    { label: 'Pending Shadow Drafts', value: status.pending_shadow_drafts },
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

      {/* Runtime KPIs */}
      <div className="grid grid-cols-2 sm:grid-cols-3 xl:grid-cols-5 gap-3">
        {kpis.map((item) => (
          <Card key={item.label}>
            <CardBody className="p-4 space-y-1">
              <div className="text-xs text-[var(--ink-muted)]">{item.label}</div>
              <div className="text-2xl font-semibold font-mono tabular-nums text-[var(--ink-primary)]">
                {item.value}
              </div>
            </CardBody>
          </Card>
        ))}
      </div>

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
