import { useEffect, useMemo, useRef, useState } from 'react';
import type { PacingEcdfPoint, PacingQuantileSummary } from '../../api/types';
import { formatHumanLatency } from './pacingMacros';

export interface EcdfChartProps {
  human: PacingEcdfPoint[];
  simulated: PacingEcdfPoint[];
  savedBaseline?: PacingEcdfPoint[] | null;
  humanQuantiles?: PacingQuantileSummary | null;
  simulatedQuantiles?: PacingQuantileSummary | null;
  ksDistance: number;
  log10Wasserstein1: number;
  loading?: boolean;
}

const WIDTH = 680;
const HEIGHT = 270;
const PAD = { top: 20, right: 20, bottom: 38, left: 48 };
const PLOT_W = WIDTH - PAD.left - PAD.right;
const PLOT_H = HEIGHT - PAD.top - PAD.bottom;

const LOG_MIN = Math.log10(1); // 1s
const LOG_MAX = Math.log10(43200); // 12h
const ANIM_GRID_STEPS = 96;
const ANIM_DURATION_MS = 200;

const X_TICKS: { sec: number; label: string }[] = [
  { sec: 1, label: '1s' },
  { sec: 5, label: '5s' },
  { sec: 15, label: '15s' },
  { sec: 60, label: '1m' },
  { sec: 300, label: '5m' },
  { sec: 1800, label: '30m' },
  { sec: 7200, label: '2h' },
  { sec: 43200, label: '12h' },
];

const Y_TICKS = [0, 0.25, 0.5, 0.75, 1.0];

const ANIM_GRID_SECS: number[] = Array.from({ length: ANIM_GRID_STEPS + 1 }, (_, i) => {
  const u = i / ANIM_GRID_STEPS;
  return Math.pow(10, LOG_MIN + u * (LOG_MAX - LOG_MIN));
});

function xForSec(sec: number): number {
  const clamped = Math.max(1, Math.min(43200, sec));
  const u = (Math.log10(clamped) - LOG_MIN) / (LOG_MAX - LOG_MIN);
  return PAD.left + u * PLOT_W;
}

function secForX(x: number): number {
  const u = Math.max(0, Math.min(1, (x - PAD.left) / PLOT_W));
  return Math.pow(10, LOG_MIN + u * (LOG_MAX - LOG_MIN));
}

function yForCdf(cdf: number): number {
  const clamped = Math.max(0, Math.min(1, cdf));
  return PAD.top + (1 - clamped) * PLOT_H;
}

function sampleCdfAt(points: PacingEcdfPoint[], tSec: number): number | null {
  if (!points || points.length === 0) return null;
  if (tSec < points[0].t_sec) return 0;
  let lo = 0;
  let hi = points.length - 1;
  while (lo < hi) {
    const mid = Math.ceil((lo + hi) / 2);
    if (points[mid].t_sec <= tSec) {
      lo = mid;
    } else {
      hi = mid - 1;
    }
  }
  return points[lo].cdf;
}

function resampleOnGrid(points: PacingEcdfPoint[]): number[] {
  if (!points || points.length === 0) return [];
  return ANIM_GRID_SECS.map((sec) => sampleCdfAt(points, sec) ?? 0);
}

function buildGridPath(gridY: number[]): string {
  if (gridY.length === 0) return '';
  const parts: string[] = [];
  for (let i = 0; i < gridY.length; i++) {
    const px = xForSec(ANIM_GRID_SECS[i]);
    const py = yForCdf(gridY[i]);
    parts.push(`${i === 0 ? 'M' : 'L'} ${px.toFixed(1)} ${py.toFixed(1)}`);
  }
  return parts.join(' ');
}

function buildStepPath(points: PacingEcdfPoint[]): string {
  if (!points || points.length === 0) return '';
  const parts: string[] = [];
  let prevY = yForCdf(0);
  for (let i = 0; i < points.length; i++) {
    const px = xForSec(points[i].t_sec);
    const py = yForCdf(points[i].cdf);
    if (i === 0) {
      parts.push(`M ${px.toFixed(1)} ${prevY.toFixed(1)} L ${px.toFixed(1)} ${py.toFixed(1)}`);
    } else {
      parts.push(`H ${px.toFixed(1)} V ${py.toFixed(1)}`);
    }
    prevY = py;
  }
  const endX = xForSec(43200);
  parts.push(`H ${endX.toFixed(1)}`);
  return parts.join(' ');
}

function prefersReducedMotion(): boolean {
  return (
    typeof window !== 'undefined' &&
    typeof window.matchMedia === 'function' &&
    window.matchMedia('(prefers-reduced-motion: reduce)').matches
  );
}

/**
 * Zero-dependency, APCA theme-token-aware log-scale Reply-Latency ECDF SVG chart (ADR 0008 §4)
 * with smooth rAF curve morphing and a stable Saved Baseline ghost curve.
 */
export function EcdfChart({
  human,
  simulated,
  savedBaseline,
  humanQuantiles,
  simulatedQuantiles,
  ksDistance,
  log10Wasserstein1,
  loading = false,
}: EcdfChartProps) {
  const [hoverSec, setHoverSec] = useState<number | null>(null);

  const targetSimGrid = useMemo(() => resampleOnGrid(simulated), [simulated]);
  const [displaySimGrid, setDisplaySimGrid] = useState<number[]>(targetSimGrid);
  const currentGridRef = useRef<number[]>(targetSimGrid);

  useEffect(() => {
    const prev = currentGridRef.current;
    if (
      targetSimGrid.length === 0 ||
      prev.length !== targetSimGrid.length ||
      prefersReducedMotion() ||
      typeof requestAnimationFrame !== 'function'
    ) {
      currentGridRef.current = targetSimGrid;
      setDisplaySimGrid(targetSimGrid);
      return;
    }

    const from = prev.slice();
    const to = targetSimGrid;
    const start = performance.now();
    let rafId = 0;

    const tick = (now: number) => {
      const elapsed = now - start;
      const t = Math.min(1, elapsed / ANIM_DURATION_MS);
      const ease = 1 - Math.pow(1 - t, 3);
      const next = from.map((y0, idx) => y0 + (to[idx] - y0) * ease);
      currentGridRef.current = next;
      setDisplaySimGrid(next);
      if (t < 1) {
        rafId = requestAnimationFrame(tick);
      }
    };

    rafId = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(rafId);
  }, [targetSimGrid]);

  const humanPath = useMemo(() => buildStepPath(human), [human]);
  const simPath = useMemo(() => buildGridPath(displaySimGrid), [displaySimGrid]);
  const ghostPath = useMemo(
    () => (savedBaseline && savedBaseline.length > 0 ? buildStepPath(savedBaseline) : ''),
    [savedBaseline],
  );

  const hoverReadout = useMemo(() => {
    if (hoverSec === null) return null;
    const hCdf = sampleCdfAt(human, hoverSec);
    const sCdf = sampleCdfAt(simulated, hoverSec);
    const diff = hCdf !== null && sCdf !== null ? Math.abs(hCdf - sCdf) : null;
    return {
      x: xForSec(hoverSec),
      sec: hoverSec,
      humanPct: hCdf !== null ? Math.round(hCdf * 100) : null,
      simPct: sCdf !== null ? Math.round(sCdf * 100) : null,
      diffPct: diff !== null ? Math.round(diff * 100) : null,
    };
  }, [hoverSec, human, simulated]);

  const handleMouseMove = (e: React.MouseEvent<SVGSVGElement>) => {
    const rect = e.currentTarget.getBoundingClientRect();
    if (rect.width <= 0) return;
    const relX = ((e.clientX - rect.left) / rect.width) * WIDTH;
    if (relX < PAD.left || relX > WIDTH - PAD.right) {
      setHoverSec(null);
      return;
    }
    setHoverSec(secForX(relX));
  };

  const hasData = human.length > 0 || simulated.length > 0;

  return (
    <div className="space-y-2.5">
      <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
        <div className="flex flex-wrap items-center gap-4">
          <span className="inline-flex items-center gap-1.5 text-[var(--ink-primary)] font-medium">
            <span
              className="inline-block w-3 h-0.5 rounded-full"
              style={{ backgroundColor: 'var(--ok-ink)' }}
            />
            Human history ({humanQuantiles?.count ?? 0})
          </span>
          <span className="inline-flex items-center gap-1.5 text-[var(--ink-primary)] font-medium">
            <span
              className="inline-block w-3 h-0.5 rounded-full"
              style={{ backgroundColor: 'var(--accent)' }}
            />
            Simulated ({simulatedQuantiles?.count ?? 0})
          </span>
          {ghostPath ? (
            <span className="inline-flex items-center gap-1.5 text-[var(--ink-muted)]">
              <span
                className="inline-block w-3 border-t border-dashed"
                style={{ borderColor: 'var(--ink-muted)' }}
              />
              Saved baseline
            </span>
          ) : null}
        </div>
        <div className="flex items-center gap-3 font-mono text-[11px] text-[var(--ink-muted)]">
          <span>
            KS <strong className="text-[var(--ink-primary)]">{ksDistance.toFixed(3)}</strong>
          </span>
          <span>
            log-W1 <strong className="text-[var(--ink-primary)]">{log10Wasserstein1.toFixed(3)}</strong>
          </span>
        </div>
      </div>

      <div className="relative rounded-[var(--radius-panel)] border border-[var(--border-subtle)] bg-[var(--surface-card)] p-2">
        {!hasData ? (
          <div className="h-[240px] flex items-center justify-center text-xs text-[var(--ink-muted)]">
            {loading ? 'Running pooled simulation…' : 'No clean reply pairs available in this window.'}
          </div>
        ) : (
          <svg
            viewBox={`0 0 ${WIDTH} ${HEIGHT}`}
            role="img"
            aria-label="Reply latency empirical cumulative distribution function"
            className="w-full h-auto block select-none"
            onMouseMove={handleMouseMove}
            onMouseLeave={() => setHoverSec(null)}
          >
            {/* Gridlines */}
            {Y_TICKS.map((yVal) => {
              const y = yForCdf(yVal);
              return (
                <g key={yVal}>
                  <line
                    x1={PAD.left}
                    y1={y}
                    x2={WIDTH - PAD.right}
                    y2={y}
                    stroke="var(--border-subtle)"
                    strokeWidth={yVal === 0.5 ? 1 : 0.75}
                    strokeDasharray={yVal === 0.5 ? '4 4' : undefined}
                  />
                  <text
                    x={PAD.left - 8}
                    y={y + 3.5}
                    textAnchor="end"
                    fontSize={10}
                    fill="var(--ink-muted)"
                    className="font-mono"
                  >
                    {Math.round(yVal * 100)}%
                  </text>
                </g>
              );
            })}

            {X_TICKS.map((tick) => {
              const x = xForSec(tick.sec);
              return (
                <g key={tick.sec}>
                  <line
                    x1={x}
                    y1={PAD.top}
                    x2={x}
                    y2={HEIGHT - PAD.bottom}
                    stroke="var(--border-subtle)"
                    strokeWidth={0.75}
                  />
                  <text
                    x={x}
                    y={HEIGHT - PAD.bottom + 15}
                    textAnchor="middle"
                    fontSize={10}
                    fill="var(--ink-muted)"
                    className="font-mono"
                  >
                    {tick.label}
                  </text>
                </g>
              );
            })}

            <text
              x={PAD.left + PLOT_W / 2}
              y={HEIGHT - 4}
              textAnchor="middle"
              fontSize={10}
              fill="var(--ink-muted)"
            >
              Time to first reply (log scale)
            </text>

            {/* p50 vertical cues */}
            {humanQuantiles?.p50 != null ? (
              <line
                x1={xForSec(humanQuantiles.p50)}
                y1={yForCdf(0.5)}
                x2={xForSec(humanQuantiles.p50)}
                y2={HEIGHT - PAD.bottom}
                stroke="var(--ok-ink)"
                strokeWidth={1}
                strokeDasharray="2 3"
                opacity={0.55}
              />
            ) : null}
            {simulatedQuantiles?.p50 != null ? (
              <line
                x1={xForSec(simulatedQuantiles.p50)}
                y1={yForCdf(0.5)}
                x2={xForSec(simulatedQuantiles.p50)}
                y2={HEIGHT - PAD.bottom}
                stroke="var(--accent)"
                strokeWidth={1}
                strokeDasharray="2 3"
                opacity={0.55}
              />
            ) : null}

            {/* Ghost curve (Saved baseline) */}
            {ghostPath ? (
              <path
                d={ghostPath}
                fill="none"
                stroke="var(--ink-muted)"
                strokeWidth={1.5}
                strokeDasharray="5 4"
                opacity={0.75}
              />
            ) : null}

            {/* Human history curve */}
            {humanPath ? (
              <path
                d={humanPath}
                fill="none"
                stroke="var(--ok-ink)"
                strokeWidth={2.25}
                strokeLinejoin="round"
              />
            ) : null}

            {/* Simulated curve (smoothly animated) */}
            {simPath ? (
              <path
                d={simPath}
                fill="none"
                stroke="var(--accent)"
                strokeWidth={2.25}
                strokeLinejoin="round"
              />
            ) : null}

            {/* Hover crosshair */}
            {hoverReadout ? (
              <g>
                <line
                  x1={hoverReadout.x}
                  y1={PAD.top}
                  x2={hoverReadout.x}
                  y2={HEIGHT - PAD.bottom}
                  stroke="var(--border-strong)"
                  strokeWidth={1}
                  strokeDasharray="3 3"
                />
                {hoverReadout.humanPct !== null ? (
                  <circle
                    cx={hoverReadout.x}
                    cy={yForCdf(hoverReadout.humanPct / 100)}
                    r={3.5}
                    fill="var(--ok-ink)"
                  />
                ) : null}
                {hoverReadout.simPct !== null ? (
                  <circle
                    cx={hoverReadout.x}
                    cy={yForCdf(hoverReadout.simPct / 100)}
                    r={3.5}
                    fill="var(--accent)"
                  />
                ) : null}
              </g>
            ) : null}
          </svg>
        )}

        {hoverReadout ? (
          <div className="pointer-events-none absolute top-3 right-3 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-card)]/95 px-2.5 py-1.5 text-[11px] font-mono shadow-sm space-y-0.5">
            <div className="font-semibold text-[var(--ink-primary)]">
              ≤ {formatHumanLatency(hoverReadout.sec)}
            </div>
            {hoverReadout.humanPct !== null ? (
              <div className="text-[var(--ok-ink)]">Human: {hoverReadout.humanPct}%</div>
            ) : null}
            {hoverReadout.simPct !== null ? (
              <div className="text-[var(--accent)]">Sim: {hoverReadout.simPct}%</div>
            ) : null}
            {hoverReadout.diffPct !== null ? (
              <div className="text-[var(--ink-muted)]">|Δ|: {hoverReadout.diffPct}%</div>
            ) : null}
          </div>
        ) : null}
      </div>
    </div>
  );
}
