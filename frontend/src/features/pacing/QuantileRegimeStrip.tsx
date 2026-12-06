import type { PacingQuantileSummary, PacingRegimeBreakdown } from '../../api/types';
import { SubtlePanel } from '../../ui/primitives';
import { formatHumanLatency } from './pacingMacros';

export interface QuantileRegimeStripProps {
  humanQuantiles: PacingQuantileSummary;
  simulatedQuantiles: PacingQuantileSummary;
  regimeBreakdown: PacingRegimeBreakdown;
  onlineDutyCycle: number;
}

const QUANTILES: { key: keyof Omit<PacingQuantileSummary, 'count'>; label: string }[] = [
  { key: 'p10', label: 'p10' },
  { key: 'p25', label: 'p25' },
  { key: 'p50', label: 'p50' },
  { key: 'p75', label: 'p75' },
  { key: 'p90', label: 'p90' },
];

export function QuantileRegimeStrip({
  humanQuantiles,
  simulatedQuantiles,
  regimeBreakdown,
  onlineDutyCycle,
}: QuantileRegimeStripProps) {
  const totalTurns =
    regimeBreakdown.in_chat +
    regimeBreakdown.warm +
    regimeBreakdown.cold +
    regimeBreakdown.quiet_clamped;

  const segments = [
    {
      key: 'in_chat',
      label: 'In-chat',
      count: regimeBreakdown.in_chat,
      color: 'var(--origin-c6)',
    },
    {
      key: 'warm',
      label: 'Warm',
      count: regimeBreakdown.warm,
      color: 'var(--origin-c1)',
    },
    {
      key: 'cold',
      label: 'Cold',
      count: regimeBreakdown.cold,
      color: 'var(--origin-c9)',
    },
    {
      key: 'quiet_clamped',
      label: 'Quiet hours',
      count: regimeBreakdown.quiet_clamped,
      color: 'var(--origin-c4)',
    },
  ];

  return (
    <div className="grid grid-cols-1 lg:grid-cols-2 gap-3">
      {/* Quantiles comparison */}
      <SubtlePanel className="p-3 space-y-2">
        <div className="flex items-center justify-between text-xs">
          <span className="font-semibold text-[var(--ink-primary)]">Reply-Latency Quantiles</span>
          <span className="font-mono text-[11px] text-[var(--ink-muted)]">
            Online duty {(onlineDutyCycle * 100).toFixed(1)}%
          </span>
        </div>
        <div className="grid grid-cols-6 gap-1.5 text-[11px] font-mono">
          <div className="text-[var(--ink-muted)]">Series</div>
          {QUANTILES.map((q) => (
            <div key={q.key} className="text-right text-[var(--ink-muted)]">
              {q.label}
            </div>
          ))}

          <div className="text-[var(--ok-ink)] font-semibold">Human</div>
          {QUANTILES.map((q) => (
            <div key={`h-${q.key}`} className="text-right text-[var(--ink-primary)]">
              {formatHumanLatency(humanQuantiles[q.key])}
            </div>
          ))}

          <div className="text-[var(--accent)] font-semibold">Sim</div>
          {QUANTILES.map((q) => (
            <div key={`s-${q.key}`} className="text-right text-[var(--ink-primary)]">
              {formatHumanLatency(simulatedQuantiles[q.key])}
            </div>
          ))}
        </div>
      </SubtlePanel>

      {/* Regime breakdown */}
      <SubtlePanel className="p-3 space-y-2.5">
        <div className="flex items-center justify-between text-xs">
          <span className="font-semibold text-[var(--ink-primary)]">Turn Regime Split</span>
          <span className="font-mono text-[11px] text-[var(--ink-muted)]">
            {totalTurns} pooled turns
          </span>
        </div>

        <div className="h-2.5 w-full rounded-full overflow-hidden bg-[var(--surface-card)] border border-[var(--border-subtle)] flex">
          {totalTurns > 0 ? (
            segments.map((seg) => {
              const pct = (seg.count / totalTurns) * 100;
              if (pct <= 0) return null;
              return (
                <div
                  key={seg.key}
                  style={{ width: `${pct}%`, backgroundColor: seg.color }}
                  title={`${seg.label}: ${seg.count} (${pct.toFixed(1)}%)`}
                />
              );
            })
          ) : null}
        </div>

        <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-[11px]">
          {segments.map((seg) => {
            const pct = totalTurns > 0 ? ((seg.count / totalTurns) * 100).toFixed(0) : '0';
            return (
              <span key={seg.key} className="inline-flex items-center gap-1.5 text-[var(--ink-muted)]">
                <span
                  className="inline-block w-2 h-2 rounded-full"
                  style={{ backgroundColor: seg.color }}
                />
                <span>{seg.label}</span>
                <span className="font-mono text-[var(--ink-primary)]">{pct}%</span>
              </span>
            );
          })}
        </div>
      </SubtlePanel>
    </div>
  );
}
