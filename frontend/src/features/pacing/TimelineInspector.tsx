import { useMemo, useState } from 'react';
import { ChevronLeft, ChevronRight } from 'lucide-react';
import type {
  SimulationChatTrace,
  SimulationContactInfo,
  SimulationFocusKnot,
  SimulationTrace,
  SimulationTurnTrace,
} from '../../api/types';
import { Badge, Button, Select, type SelectOption } from '../../ui/primitives';
import { formatHumanLatency } from './pacingMacros';

export interface TimelineInspectorProps {
  trace: SimulationTrace;
  selectedChatId?: number | null;
  onSelectChatId?: (chatId: number) => void;
}

interface SessionWindow {
  index: number;
  startMs: number;
  endMs: number;
  turnCount: number;
}

const SESSION_GAP_MS = 3600 * 1000; // 1h
const WIDTH = 800;
const PAD = { left: 56, right: 16 };
const PLOT_W = WIDTH - PAD.left - PAD.right;

// 3 synced tracks vertically
const T1_TOP = 16;
const T1_H = 66; // Swimlane (peer / human / sim)
const T2_TOP = 98;
const T2_H = 88; // focus(t) exponential decay curve
const T3_TOP = 202;
const T3_H = 54; // Presence & execution strip
const AXIS_Y = 274;
const HEIGHT = 294;

function parseOffsetMin(tz: string): number {
  const m = tz?.match(/^([+-])(\d{2}):(\d{2})$/);
  if (!m) return 0;
  const sign = m[1] === '-' ? -1 : 1;
  return sign * (Number(m[2]) * 60 + Number(m[3]));
}

function parseWindowMins(spec: string): [number, number] | null {
  const m = spec.trim().match(/^(\d{2}):(\d{2})-(\d{2}):(\d{2})$/);
  if (!m) return null;
  return [Number(m[1]) * 60 + Number(m[2]), Number(m[3]) * 60 + Number(m[4])];
}

function buildQuietIntervals(
  startMs: number,
  endMs: number,
  windows: string[],
  tz: string,
): { startMs: number; endMs: number }[] {
  if (!windows || windows.length === 0 || endMs <= startMs) return [];
  const parsed = windows.map(parseWindowMins).filter((w): w is [number, number] => w !== null);
  if (parsed.length === 0) return [];
  const offsetMs = parseOffsetMin(tz) * 60_000;

  // Step through window in 10-minute increments to shade quiet hours cleanly.
  const stepMs = 10 * 60_000;
  const quiet: { startMs: number; endMs: number }[] = [];
  let inQuiet = false;
  let curStart = startMs;

  const isOpen = (utcMs: number): boolean => {
    const localMs = utcMs + offsetMs;
    const dayMin = (((Math.floor(localMs / 60_000) % 1440) + 1440) % 1440);
    return parsed.some(([s, e]) => (s <= e ? dayMin >= s && dayMin <= e : dayMin >= s || dayMin <= e));
  };

  for (let t = startMs; t < endMs; t += stepMs) {
    const nextT = Math.min(endMs, t + stepMs);
    const open = isOpen((t + nextT) / 2);
    if (!open && !inQuiet) {
      inQuiet = true;
      curStart = t;
    } else if (open && inQuiet) {
      inQuiet = false;
      quiet.push({ startMs: curStart, endMs: t });
    }
  }
  if (inQuiet) {
    quiet.push({ startMs: curStart, endMs });
  }
  return quiet;
}

function segmentSessions(
  contact: SimulationContactInfo | undefined,
  chatTrace: SimulationChatTrace | undefined,
): SessionWindow[] {
  const stamps: number[] = [];
  if (contact) {
    for (const p of contact.peer_messages) stamps.push(p.ts_ms);
    for (const h of contact.human_replies) stamps.push(h.reply_ts_ms);
  }
  if (chatTrace) {
    for (const t of chatTrace.turns) {
      stamps.push(t.first_arrival_ms, t.send_complete_at_ms);
    }
  }
  if (stamps.length === 0) return [];
  stamps.sort((a, b) => a - b);

  const raw: { startMs: number; endMs: number }[] = [];
  let sStart = stamps[0];
  let sEnd = stamps[0];
  for (let i = 1; i < stamps.length; i++) {
    if (stamps[i] - sEnd >= SESSION_GAP_MS) {
      raw.push({ startMs: sStart, endMs: sEnd });
      sStart = stamps[i];
      sEnd = stamps[i];
    } else {
      sEnd = stamps[i];
    }
  }
  raw.push({ startMs: sStart, endMs: sEnd });

  const turns = chatTrace?.turns ?? [];
  return raw.map((seg, idx) => {
    const pad = Math.max(60_000, Math.round((seg.endMs - seg.startMs) * 0.08));
    const winStart = seg.startMs - pad;
    const winEnd = seg.endMs + Math.max(pad, 120_000);
    const turnCount = turns.filter(
      (t) => t.first_arrival_ms >= seg.startMs && t.first_arrival_ms <= seg.endMs,
    ).length;
    return { index: idx, startMs: winStart, endMs: winEnd, turnCount };
  });
}

function buildFocusCurvePath(
  knots: SimulationFocusKnot[],
  halfLifeSec: number,
  winStart: number,
  winEnd: number,
  xForMs: (ms: number) => number,
  yForFocus: (f: number) => number,
): string {
  if (!knots || knots.length === 0 || winEnd <= winStart) return '';
  const hlMs = Math.max(1000, halfLifeSec * 1000);
  const decay = (f0: number, dtMs: number) =>
    dtMs <= 0 ? f0 : f0 * Math.pow(0.5, dtMs / hlMs);

  // Find last knot before winStart to seed initial focus
  let curFocus = 0;
  let curTs = winStart;
  const visibleKnots: SimulationFocusKnot[] = [];
  for (const k of knots) {
    if (k.ts_ms < winStart) {
      curFocus = k.focus_after;
      curTs = k.ts_ms;
    } else if (k.ts_ms <= winEnd) {
      visibleKnots.push(k);
    }
  }

  const pts: [number, number][] = [];
  const sampleDecaySegment = (fromMs: number, toMs: number, fStart: number) => {
    const steps = 16;
    for (let i = 0; i <= steps; i++) {
      const t = fromMs + ((toMs - fromMs) * i) / steps;
      const f = decay(fStart, t - fromMs);
      pts.push([xForMs(t), yForFocus(f)]);
    }
  };

  let segStartMs = winStart;
  let segStartFocus = decay(curFocus, winStart - curTs);
  pts.push([xForMs(winStart), yForFocus(segStartFocus)]);

  for (const k of visibleKnots) {
    sampleDecaySegment(segStartMs, k.ts_ms, segStartFocus);
    pts.push([xForMs(k.ts_ms), yForFocus(k.focus_after)]);
    segStartMs = k.ts_ms;
    segStartFocus = k.focus_after;
  }
  sampleDecaySegment(segStartMs, winEnd, segStartFocus);

  return pts
    .map(([x, y], i) => `${i === 0 ? 'M' : 'L'} ${x.toFixed(1)} ${y.toFixed(1)}`)
    .join(' ');
}

function formatClockTime(ms: number): string {
  const d = new Date(ms);
  return d.toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' });
}

function formatSessionLabel(win: SessionWindow): string {
  const d = new Date(win.startMs);
  const datePart = d.toLocaleDateString(undefined, { month: 'short', day: 'numeric' });
  const timePart = d.toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' });
  const durMin = Math.max(1, Math.round((win.endMs - win.startMs) / 60_000));
  return `#${win.index + 1} · ${datePart} ${timePart} (${durMin}m, ${win.turnCount} turns)`;
}

/**
 * Single-seed 3-track interactive pacing timeline inspector (ADR 0008 §4):
 * Swimlane (peer / human / simulated), continuous exponential focus(t), and presence/execution strip.
 */
export function TimelineInspector({
  trace,
  selectedChatId,
  onSelectChatId,
}: TimelineInspectorProps) {
  const contacts = trace.contacts ?? [];
  const scenario = trace.scenarios?.[0];
  const chatTraces = scenario?.chats ?? [];

  const [localChatId, setLocalChatId] = useState<number | null>(null);
  const effectiveChatId =
    selectedChatId ??
    (localChatId && contacts.some((c) => c.chat_id === localChatId)
      ? localChatId
      : contacts[0]?.chat_id ?? null);

  const activeContact = contacts.find((c) => c.chat_id === effectiveChatId);
  const activeChatTrace = chatTraces.find((c) => c.chat_id === effectiveChatId);

  const sessions = useMemo(
    () => segmentSessions(activeContact, activeChatTrace),
    [activeContact, activeChatTrace],
  );

  // Default to the most recent session with turns
  const defaultSessionIdx = useMemo(() => {
    for (let i = sessions.length - 1; i >= 0; i--) {
      if (sessions[i].turnCount > 0) return i;
    }
    return Math.max(0, sessions.length - 1);
  }, [sessions]);

  const [sessionIdx, setSessionIdx] = useState<number | null>(null);
  const activeSessionIdx =
    sessionIdx !== null && sessionIdx >= 0 && sessionIdx < sessions.length
      ? sessionIdx
      : defaultSessionIdx;
  const activeSession = sessions[activeSessionIdx];

  const [hoveredTurn, setHoveredTurn] = useState<SimulationTurnTrace | null>(null);

  const chatOptions: SelectOption[] = useMemo(
    () =>
      contacts.map((c) => ({
        value: String(c.chat_id),
        label: `${c.display_name || c.chat_id} (${c.profile})`,
      })),
    [contacts],
  );

  const sessionOptions: SelectOption[] = useMemo(
    () =>
      sessions.map((s) => ({
        value: String(s.index),
        label: formatSessionLabel(s),
      })),
    [sessions],
  );

  if (!activeSession || !activeContact || !activeChatTrace) {
    return (
      <div className="rounded-[var(--radius-panel)] border border-[var(--border-subtle)] bg-[var(--surface-card)] p-6 text-center text-xs text-[var(--ink-muted)]">
        No single-seed timeline events available for this scope and lookback window.
      </div>
    );
  }

  const winStart = activeSession.startMs;
  const winEnd = Math.max(winStart + 60_000, activeSession.endMs);
  const span = winEnd - winStart;

  const xForMs = (ms: number) => PAD.left + ((ms - winStart) / span) * PLOT_W;
  const clampX = (ms: number) => Math.max(PAD.left, Math.min(WIDTH - PAD.right, xForMs(ms)));
  const yForFocus = (f: number) => T2_TOP + (1 - Math.max(0, Math.min(1, f))) * T2_H;

  const quietIntervals = buildQuietIntervals(
    winStart,
    winEnd,
    activeContact.availability_windows,
    trace.timezone,
  );

  const visiblePeers = activeContact.peer_messages.filter(
    (p) => p.ts_ms >= winStart && p.ts_ms <= winEnd,
  );
  const visibleHumanReplies = activeContact.human_replies.filter(
    (h) => h.reply_ts_ms >= winStart && h.reply_ts_ms <= winEnd,
  );
  const visibleTurns = activeChatTrace.turns.filter(
    (t) => t.send_complete_at_ms >= winStart && t.first_arrival_ms <= winEnd,
  );
  const visibleInChat = activeChatTrace.in_chat_intervals.filter(
    (iv) => iv.end_ms >= winStart && iv.start_ms <= winEnd,
  );
  const visibleOnline = activeChatTrace.online_intervals.filter(
    (iv) => iv.end_ms >= winStart && iv.start_ms <= winEnd,
  );

  const focusPath = buildFocusCurvePath(
    activeChatTrace.focus_knots,
    trace.focus_half_life_sec || 150,
    winStart,
    winEnd,
    xForMs,
    yForFocus,
  );

  const focusAreaPath = focusPath
    ? `${focusPath} L ${xForMs(winEnd).toFixed(1)} ${(T2_TOP + T2_H).toFixed(1)} L ${xForMs(winStart).toFixed(1)} ${(T2_TOP + T2_H).toFixed(1)} Z`
    : '';

  const timeTicks = [0, 0.25, 0.5, 0.75, 1].map((u) => {
    const ms = winStart + u * span;
    return { x: xForMs(ms), label: formatClockTime(ms) };
  });

  return (
    <div className="space-y-3">
      {/* Toolbar */}
      <div className="flex flex-wrap items-center justify-between gap-2.5">
        <div className="flex flex-wrap items-center gap-2">
          {contacts.length > 1 ? (
            <Select
              ariaLabel="Timeline chat"
              value={String(effectiveChatId ?? '')}
              options={chatOptions}
              onChange={(val) => {
                const next = Number(val);
                setLocalChatId(next);
                setSessionIdx(null);
                setHoveredTurn(null);
                onSelectChatId?.(next);
              }}
              className="w-48"
            />
          ) : null}

          <div className="inline-flex items-center gap-1">
            <Button
              variant="ghost"
              size="sm"
              disabled={activeSessionIdx <= 0}
              onClick={() => {
                setSessionIdx(Math.max(0, activeSessionIdx - 1));
                setHoveredTurn(null);
              }}
              aria-label="Previous session"
            >
              <ChevronLeft className="w-3.5 h-3.5" />
            </Button>
            <Select
              ariaLabel="Conversation session"
              value={String(activeSessionIdx)}
              options={sessionOptions}
              onChange={(val) => {
                setSessionIdx(Number(val));
                setHoveredTurn(null);
              }}
              className="w-64"
            />
            <Button
              variant="ghost"
              size="sm"
              disabled={activeSessionIdx >= sessions.length - 1}
              onClick={() => {
                setSessionIdx(Math.min(sessions.length - 1, activeSessionIdx + 1));
                setHoveredTurn(null);
              }}
              aria-label="Next session"
            >
              <ChevronRight className="w-3.5 h-3.5" />
            </Button>
          </div>
        </div>

        <div className="flex flex-wrap items-center gap-3 text-[11px] text-[var(--ink-muted)]">
          <span className="inline-flex items-center gap-1">
            <span className="w-2 h-2 rounded-full bg-[var(--ink-muted)]" /> Peer
          </span>
          <span className="inline-flex items-center gap-1">
            <span className="w-2 h-2 rotate-45 bg-[var(--ok-ink)]" /> Human reply
          </span>
          <span className="inline-flex items-center gap-1">
            <span className="w-2 h-2 rounded-full bg-[var(--accent)]" /> Sim reply
          </span>
          <span className="inline-flex items-center gap-1">
            <span className="w-3 h-1.5 rounded bg-[var(--ok-ink)]/55" /> In-chat hold
          </span>
          <Badge tone="neutral" mono>
            seed {trace.seed}
          </Badge>
        </div>
      </div>

      {/* 3-Track SVG */}
      <div className="rounded-[var(--radius-panel)] border border-[var(--border-subtle)] bg-[var(--surface-card)] p-2 overflow-x-auto">
        <svg
          viewBox={`0 0 ${WIDTH} ${HEIGHT}`}
          role="img"
          aria-label="Single-seed 3-track pacing timeline"
          className="w-full min-w-[620px] h-auto block select-none"
        >
          {/* Quiet-hours shading across all 3 tracks */}
          {quietIntervals.map((q, idx) => {
            const x1 = clampX(q.startMs);
            const x2 = clampX(q.endMs);
            return (
              <rect
                key={`q-${idx}`}
                x={x1}
                y={T1_TOP}
                width={Math.max(1, x2 - x1)}
                height={T3_TOP + T3_H - T1_TOP}
                fill="var(--warn-bg)"
                opacity={0.45}
              />
            );
          })}

          {/* Track backgrounds & labels */}
          <rect
            x={PAD.left}
            y={T1_TOP}
            width={PLOT_W}
            height={T1_H}
            fill="none"
            stroke="var(--border-subtle)"
            strokeWidth={0.75}
            rx={6}
          />
          <text x={PAD.left - 8} y={T1_TOP + 18} textAnchor="end" fontSize={9.5} fill="var(--ink-muted)">
            Peer
          </text>
          <text x={PAD.left - 8} y={T1_TOP + 38} textAnchor="end" fontSize={9.5} fill="var(--ok-ink)">
            Human
          </text>
          <text x={PAD.left - 8} y={T1_TOP + 58} textAnchor="end" fontSize={9.5} fill="var(--accent)">
            Sim
          </text>

          {/* Track 1: Peer, Human, Sim events */}
          {visiblePeers.map((p) => (
            <circle
              key={`p-${p.msg_id}`}
              cx={clampX(p.ts_ms)}
              cy={T1_TOP + 15}
              r={2.8}
              fill="var(--ink-muted)"
            />
          ))}
          {visibleHumanReplies.map((h, idx) => {
            const cx = clampX(h.reply_ts_ms);
            const cy = T1_TOP + 35;
            return (
              <polygon
                key={`h-${idx}`}
                points={`${cx},${cy - 3.5} ${cx + 3.5},${cy} ${cx},${cy + 3.5} ${cx - 3.5},${cy}`}
                fill="var(--ok-ink)"
              />
            );
          })}
          {visibleTurns.map((t) => {
            const xArr = clampX(t.last_arrival_ms);
            const xRep = clampX(t.first_reply_at_ms);
            const isHovered = hoveredTurn?.turn_index === t.turn_index;
            return (
              <g
                key={`t-${t.turn_index}`}
                className="cursor-pointer"
                onMouseEnter={() => setHoveredTurn(t)}
                onMouseLeave={() => setHoveredTurn(null)}
              >
                <line
                  x1={xArr}
                  y1={T1_TOP + 54}
                  x2={xRep}
                  y2={T1_TOP + 54}
                  stroke="var(--accent)"
                  strokeWidth={isHovered ? 2.5 : 1.25}
                  opacity={0.75}
                />
                <circle
                  cx={xRep}
                  cy={T1_TOP + 54}
                  r={isHovered ? 4.8 : 3.4}
                  fill={t.quiet_hours_clamped ? 'var(--warn-ink)' : 'var(--accent)'}
                />
              </g>
            );
          })}

          {/* Track 2: focus(t) */}
          <rect
            x={PAD.left}
            y={T2_TOP}
            width={PLOT_W}
            height={T2_H}
            fill="none"
            stroke="var(--border-subtle)"
            strokeWidth={0.75}
            rx={6}
          />
          {[0, 0.5, 1].map((f) => (
            <g key={`f-${f}`}>
              <line
                x1={PAD.left}
                y1={yForFocus(f)}
                x2={WIDTH - PAD.right}
                y2={yForFocus(f)}
                stroke="var(--border-subtle)"
                strokeWidth={0.6}
                strokeDasharray="3 3"
              />
              <text
                x={PAD.left - 8}
                y={yForFocus(f) + 3}
                textAnchor="end"
                fontSize={9.5}
                fill="var(--ink-muted)"
                className="font-mono"
              >
                {f.toFixed(1)}
              </text>
            </g>
          ))}
          <text
            x={PAD.left + 8}
            y={T2_TOP + 13}
            fontSize={9.5}
            fill="var(--ink-muted)"
            className="font-mono"
          >
            focus(t)
          </text>
          {focusAreaPath ? (
            <path d={focusAreaPath} fill="var(--accent)" opacity={0.12} />
          ) : null}
          {focusPath ? (
            <path
              d={focusPath}
              fill="none"
              stroke="var(--accent)"
              strokeWidth={1.8}
              strokeLinejoin="round"
            />
          ) : null}

          {/* Track 3: Presence & Execution */}
          <rect
            x={PAD.left}
            y={T3_TOP}
            width={PLOT_W}
            height={T3_H}
            fill="none"
            stroke="var(--border-subtle)"
            strokeWidth={0.75}
            rx={6}
          />
          <text x={PAD.left - 8} y={T3_TOP + 18} textAnchor="end" fontSize={9.5} fill="var(--ink-muted)">
            Online
          </text>
          <text x={PAD.left - 8} y={T3_TOP + 34} textAnchor="end" fontSize={9.5} fill="var(--ok-ink)">
            In-chat
          </text>
          <text x={PAD.left - 8} y={T3_TOP + 49} textAnchor="end" fontSize={9.5} fill="var(--override-ink)">
            Turn
          </text>

          {visibleOnline.map((iv, idx) => {
            const x1 = clampX(iv.start_ms);
            const x2 = clampX(iv.end_ms);
            return (
              <rect
                key={`on-${idx}`}
                x={x1}
                y={T3_TOP + 10}
                width={Math.max(2, x2 - x1)}
                height={9}
                rx={3}
                fill="var(--ink-muted)"
                opacity={0.35}
              />
            );
          })}
          {visibleInChat.map((iv, idx) => {
            const x1 = clampX(iv.start_ms);
            const x2 = clampX(iv.end_ms);
            return (
              <rect
                key={`ic-${idx}`}
                x={x1}
                y={T3_TOP + 25}
                width={Math.max(2, x2 - x1)}
                height={9}
                rx={3}
                fill="var(--ok-ink)"
                opacity={0.6}
              />
            );
          })}
          {visibleTurns.map((t) => {
            const x1 = clampX(t.turn_start_ms);
            const x2 = clampX(t.send_complete_at_ms);
            return (
              <rect
                key={`ex-${t.turn_index}`}
                x={x1}
                y={T3_TOP + 40}
                width={Math.max(2.5, x2 - x1)}
                height={9}
                rx={3}
                fill="var(--override-ink)"
                opacity={hoveredTurn?.turn_index === t.turn_index ? 1 : 0.7}
                className="cursor-pointer"
                onMouseEnter={() => setHoveredTurn(t)}
                onMouseLeave={() => setHoveredTurn(null)}
              />
            );
          })}

          {/* Time axis */}
          {timeTicks.map((tick, idx) => (
            <text
              key={`ax-${idx}`}
              x={tick.x}
              y={AXIS_Y + 6}
              textAnchor={idx === 0 ? 'start' : idx === timeTicks.length - 1 ? 'end' : 'middle'}
              fontSize={10}
              fill="var(--ink-muted)"
              className="font-mono"
            >
              {tick.label}
            </text>
          ))}
        </svg>
      </div>

      {/* Turn detail readout */}
      <div className="min-h-[34px] rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-subtle)] px-3 py-2 text-[11px] font-mono text-[var(--ink-muted)] flex flex-wrap items-center gap-x-4 gap-y-1">
        {hoveredTurn ? (
          <>
            <span className="font-semibold text-[var(--ink-primary)]">
              Turn #{hoveredTurn.turn_index + 1}
            </span>
            <Badge tone={hoveredTurn.regime === 'in_chat' ? 'ok' : hoveredTurn.regime === 'quiet_clamped' ? 'warn' : 'accent'}>
              {hoveredTurn.regime}
            </Badge>
            <span>pickup {formatHumanLatency(hoveredTurn.pickup_delay_sec)}</span>
            <span>read {formatHumanLatency(hoveredTurn.time_to_read_sec)}</span>
            <span>reply {formatHumanLatency(hoveredTurn.time_to_first_reply_sec)}</span>
            <span>
              focus {hoveredTurn.focus_before_settle.toFixed(2)} → {hoveredTurn.focus_after_send.toFixed(2)}
            </span>
            <span>hold {formatHumanLatency(hoveredTurn.hold_in_chat_sec)}</span>
            <span>dwell={hoveredTurn.dwell_level}</span>
            {hoveredTurn.early_read ? <Badge tone="ok">early_read</Badge> : null}
          </>
        ) : (
          <span>Hover a simulated turn dot or execution bar to inspect pickup, focus, and hold timing.</span>
        )}
      </div>
    </div>
  );
}
