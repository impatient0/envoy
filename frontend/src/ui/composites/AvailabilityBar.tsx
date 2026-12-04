import { useEffect, useRef, useState, type PointerEvent as ReactPointerEvent } from 'react';
import { Plus, Trash2 } from 'lucide-react';
import { Button } from '../primitives';
import { TimePicker24h, pad2 } from './TimePicker24h';

export const MINUTES_PER_DAY = 1440;
export const SNAP_MINUTES = 15;

export interface MinuteRange {
  startMin: number;
  endMin: number;
}

export interface TimelineSegment extends MinuteRange {
  isStartEdge: boolean;
  isEndEdge: boolean;
}

const WINDOW_REGEX = /^([01]\d|2[0-3]):([0-5]\d)-([01]\d|2[0-3]):([0-5]\d)$/;
const HOUR_TICKS = [0, 3, 6, 9, 12, 15, 18, 21, 24] as const;

export function wrapMinutes(min: number): number {
  return ((min % MINUTES_PER_DAY) + MINUTES_PER_DAY) % MINUTES_PER_DAY;
}

export function snapMinutes(min: number, step = SNAP_MINUTES): number {
  return Math.round(min / step) * step;
}

export function formatMinutes(min: number): string {
  const wrapped = wrapMinutes(min);
  return `${pad2(Math.floor(wrapped / 60))}:${pad2(wrapped % 60)}`;
}

export function parseWindowRange(spec: string): MinuteRange | null {
  const match = WINDOW_REGEX.exec(spec.trim());
  if (!match) return null;
  const startMin = Number(match[1]) * 60 + Number(match[2]);
  const endMin = Number(match[3]) * 60 + Number(match[4]);
  return { startMin, endMin };
}

export function formatWindowRange(startMin: number, endMin: number): string {
  return `${formatMinutes(startMin)}-${formatMinutes(endMin)}`;
}

export function formatDurationParts(totalMinutes: number): string {
  const hours = Math.floor(totalMinutes / 60);
  const mins = totalMinutes % 60;
  if (hours > 0 && mins > 0) return `${hours}h ${mins}m`;
  if (hours > 0) return `${hours}h`;
  return `${mins}m`;
}

export function formatWindowSpan(spec: string): { label: string; overnight: boolean; valid: boolean } {
  const parsed = parseWindowRange(spec);
  if (!parsed || parsed.startMin === parsed.endMin) {
    return { label: '0m', overnight: false, valid: false };
  }
  if (parsed.startMin < parsed.endMin) {
    return {
      label: formatDurationParts(parsed.endMin - parsed.startMin),
      overnight: false,
      valid: true,
    };
  }
  const overnightSpan = MINUTES_PER_DAY - parsed.startMin + parsed.endMin;
  return {
    label: `overnight · ${formatDurationParts(overnightSpan)}`,
    overnight: true,
    valid: true,
  };
}

export function splitRangeToSegments(range: MinuteRange): TimelineSegment[] {
  if (range.startMin === range.endMin) return [];
  if (range.startMin < range.endMin) {
    return [{ startMin: range.startMin, endMin: range.endMin, isStartEdge: true, isEndEdge: true }];
  }
  const segments: TimelineSegment[] = [
    {
      startMin: range.startMin,
      endMin: MINUTES_PER_DAY,
      isStartEdge: true,
      isEndEdge: range.endMin === 0,
    },
  ];
  if (range.endMin > 0) {
    segments.push({
      startMin: 0,
      endMin: range.endMin,
      isStartEdge: false,
      isEndEdge: true,
    });
  }
  return segments;
}

/**
 * Computes an updated range for `move`, `resize-start`, or `resize-end` drags without clamping at
 * `00:00` or `24:00`: deltas snap to 15m and wrap modulo 1440 while preventing collapse to `start === end`.
 */
export function applyWindowDrag(
  initial: MinuteRange,
  mode: 'move' | 'resize-start' | 'resize-end',
  deltaMin: number,
  prev: MinuteRange = initial,
): MinuteRange {
  const snappedDelta = snapMinutes(deltaMin);

  if (mode === 'move') {
    return {
      startMin: wrapMinutes(initial.startMin + snappedDelta),
      endMin: wrapMinutes(initial.endMin + snappedDelta),
    };
  }

  if (mode === 'resize-end') {
    const candidateEnd = wrapMinutes(snapMinutes(initial.endMin + deltaMin));
    if (candidateEnd === initial.startMin) {
      const distForward = wrapMinutes(prev.endMin - initial.startMin);
      const guardEnd =
        distForward > 0 && distForward <= MINUTES_PER_DAY / 2
          ? wrapMinutes(initial.startMin + SNAP_MINUTES)
          : wrapMinutes(initial.startMin - SNAP_MINUTES);
      return { startMin: initial.startMin, endMin: guardEnd };
    }
    return { startMin: initial.startMin, endMin: candidateEnd };
  }

  const candidateStart = wrapMinutes(snapMinutes(initial.startMin + deltaMin));
  if (candidateStart === initial.endMin) {
    const distBackward = wrapMinutes(initial.endMin - prev.startMin);
    const guardStart =
      distBackward > 0 && distBackward <= MINUTES_PER_DAY / 2
        ? wrapMinutes(initial.endMin - SNAP_MINUTES)
        : wrapMinutes(initial.endMin + SNAP_MINUTES);
    return { startMin: guardStart, endMin: initial.endMin };
  }
  return { startMin: candidateStart, endMin: initial.endMin };
}

export function computePaintRange(anchorMin: number, deltaMin: number): MinuteRange | null {
  const snappedDelta = snapMinutes(deltaMin);
  if (snappedDelta === 0) return null;
  if (snappedDelta > 0) {
    const endMin = wrapMinutes(anchorMin + snappedDelta);
    return {
      startMin: anchorMin,
      endMin: endMin === anchorMin ? wrapMinutes(anchorMin - SNAP_MINUTES) : endMin,
    };
  }
  const startMin = wrapMinutes(anchorMin + snappedDelta);
  return {
    startMin: startMin === anchorMin ? wrapMinutes(anchorMin + SNAP_MINUTES) : startMin,
    endMin: anchorMin,
  };
}

interface DragSession {
  mode: 'move' | 'resize-start' | 'resize-end' | 'create';
  windowIndex: number | null;
  startClientX: number;
  trackWidth: number;
  initialRange: MinuteRange;
  currentRange: MinuteRange;
  hasMoved: boolean;
}

export interface AvailabilityTimelineProps {
  windows: string[];
  onChange?: (next: string[]) => void;
  disabled?: boolean;
  highlightedIndex?: number | null;
  onHoverIndexChange?: (idx: number | null) => void;
}

export function AvailabilityTimeline({
  windows,
  onChange,
  disabled = false,
  highlightedIndex = null,
  onHoverIndexChange,
}: AvailabilityTimelineProps) {
  const interactive = Boolean(onChange) && !disabled;
  const trackRef = useRef<HTMLDivElement>(null);
  const windowsRef = useRef(windows);
  const onChangeRef = useRef(onChange);
  const onHoverRef = useRef(onHoverIndexChange);
  windowsRef.current = windows;
  onChangeRef.current = onChange;
  onHoverRef.current = onHoverIndexChange;

  const [dragState, setDragState] = useState<DragSession | null>(null);
  const dragRef = useRef<DragSession | null>(null);

  const clientXToRawMinutes = (clientX: number, rect: DOMRect): number => {
    const safeX = Number.isFinite(clientX) ? clientX : rect.left;
    const width = rect.width > 0 ? rect.width : 1;
    return ((safeX - rect.left) / width) * MINUTES_PER_DAY;
  };

  useEffect(() => {
    if (!dragState) return;

    const handlePointerMove = (e: globalThis.PointerEvent) => {
      const current = dragRef.current;
      if (!current) return;
      const safeClientX = Number.isFinite(e.clientX) ? e.clientX : current.startClientX;
      const dx = safeClientX - current.startClientX;
      const deltaMin = (dx / (current.trackWidth > 0 ? current.trackWidth : 1)) * MINUTES_PER_DAY;
      const hasMoved = current.hasMoved || Math.abs(dx) >= 4;

      if (current.mode === 'create') {
        const painted = hasMoved ? computePaintRange(current.initialRange.startMin, deltaMin) : null;
        const nextRange = painted ?? current.initialRange;
        const nextSession: DragSession = { ...current, hasMoved, currentRange: nextRange };
        dragRef.current = nextSession;
        setDragState(nextSession);
        return;
      }

      const nextRange = applyWindowDrag(
        current.initialRange,
        current.mode,
        deltaMin,
        current.currentRange,
      );
      const nextSession: DragSession = { ...current, hasMoved, currentRange: nextRange };
      dragRef.current = nextSession;
      setDragState(nextSession);

      if (current.windowIndex !== null && onChangeRef.current) {
        const nextSpec = formatWindowRange(nextRange.startMin, nextRange.endMin);
        const latestWindows = windowsRef.current;
        if (latestWindows[current.windowIndex] !== nextSpec) {
          const updated = [...latestWindows];
          updated[current.windowIndex] = nextSpec;
          onChangeRef.current(updated);
        }
      }
    };

    const handlePointerUp = () => {
      const current = dragRef.current;
      if (current && current.mode === 'create' && onChangeRef.current) {
        const finalRange = current.hasMoved
          ? current.currentRange
          : {
              startMin: current.initialRange.startMin,
              endMin: wrapMinutes(current.initialRange.startMin + 120),
            };
        if (finalRange.startMin !== finalRange.endMin) {
          onChangeRef.current([
            ...windowsRef.current,
            formatWindowRange(finalRange.startMin, finalRange.endMin),
          ]);
        }
      }
      dragRef.current = null;
      setDragState(null);
      onHoverRef.current?.(null);
    };

    window.addEventListener('pointermove', handlePointerMove);
    window.addEventListener('pointerup', handlePointerUp);
    window.addEventListener('pointercancel', handlePointerUp);
    return () => {
      window.removeEventListener('pointermove', handlePointerMove);
      window.removeEventListener('pointerup', handlePointerUp);
      window.removeEventListener('pointercancel', handlePointerUp);
    };
  }, [Boolean(dragState)]);

  const startBarDrag = (
    e: ReactPointerEvent,
    idx: number,
    mode: 'move' | 'resize-start' | 'resize-end',
  ) => {
    if (!interactive) return;
    e.stopPropagation();
    e.preventDefault();
    const parsed = parseWindowRange(windows[idx]);
    if (!parsed || parsed.startMin === parsed.endMin) return;
    const rect = trackRef.current?.getBoundingClientRect();
    const session: DragSession = {
      mode,
      windowIndex: idx,
      startClientX: e.clientX,
      trackWidth: rect?.width ?? 360,
      initialRange: parsed,
      currentRange: parsed,
      hasMoved: false,
    };
    dragRef.current = session;
    setDragState(session);
    onHoverIndexChange?.(idx);
  };

  const handleTrackPointerDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    if (!interactive) return;
    if (typeof e.button === 'number' && e.button !== 0) return;
    const rect = trackRef.current?.getBoundingClientRect();
    if (!rect) return;
    e.preventDefault();
    const anchorMin = wrapMinutes(snapMinutes(clientXToRawMinutes(e.clientX, rect)));
    const initialRange: MinuteRange = {
      startMin: anchorMin,
      endMin: wrapMinutes(anchorMin + 120),
    };
    const session: DragSession = {
      mode: 'create',
      windowIndex: null,
      startClientX: e.clientX,
      trackWidth: rect.width,
      initialRange,
      currentRange: initialRange,
      hasMoved: false,
    };
    dragRef.current = session;
    setDragState(session);
  };

  const parsedEntries = windows.map((spec, idx) => {
    const parsed =
      dragState && dragState.windowIndex === idx ? dragState.currentRange : parseWindowRange(spec);
    return {
      idx,
      spec,
      range: parsed,
      segments: parsed ? splitRangeToSegments(parsed) : [],
    };
  });

  const paintPreviewSegments =
    dragState && dragState.mode === 'create' && dragState.hasMoved
      ? splitRangeToSegments(dragState.currentRange)
      : [];

  const activeTooltip = (() => {
    if (!dragState) return null;
    if (dragState.mode === 'create' && !dragState.hasMoved) return null;
    const range = dragState.currentRange;
    const segments = splitRangeToSegments(range);
    const anchorSeg = segments[0];
    if (!anchorSeg) return null;
    const midPct = (((anchorSeg.startMin + anchorSeg.endMin) / 2) / MINUTES_PER_DAY) * 100;
    return {
      leftPct: Math.max(8, Math.min(92, midPct)),
      label: `${formatMinutes(range.startMin)}–${formatMinutes(range.endMin)}`,
    };
  })();

  return (
    <div className="space-y-1.5 select-none">
      <div className="relative pt-1">
        {activeTooltip ? (
          <div
            role="status"
            aria-live="polite"
            style={{ left: `${activeTooltip.leftPct}%` }}
            className="absolute -top-6 -translate-x-1/2 z-20 px-2 py-0.5 rounded-[var(--radius-pill)] bg-[var(--ink-primary)] text-[var(--surface-card)] font-mono text-[11px] leading-tight shadow-[var(--shadow-float)] pointer-events-none whitespace-nowrap"
          >
            {activeTooltip.label}
          </div>
        ) : null}

        <div
          ref={trackRef}
          onPointerDown={handleTrackPointerDown}
          data-testid="availability-timeline-track"
          aria-label={`Availability timeline: ${windows.join(', ') || 'none'}`}
          className={[
            'relative h-9 w-full rounded-[var(--radius-ctrl)] overflow-hidden',
            'bg-[var(--surface-subtle)] border border-[var(--border-subtle)]',
            interactive ? 'cursor-crosshair touch-none' : 'cursor-default',
          ].join(' ')}
        >
          {/* Subtle 3-hour grid lines */}
          {HOUR_TICKS.slice(1, -1).map((hr) => (
            <div
              key={hr}
              aria-hidden="true"
              style={{ left: `${(hr / 24) * 100}%` }}
              className="absolute top-0 bottom-0 w-px bg-[var(--border-subtle)]/80 pointer-events-none"
            />
          ))}

          {/* Existing window bars */}
          {parsedEntries.map(({ idx, spec, segments }) => {
            const isHighlighted =
              highlightedIndex === idx || (dragState !== null && dragState.windowIndex === idx);
            return segments.map((seg, segIdx) => {
              const leftPct = (seg.startMin / MINUTES_PER_DAY) * 100;
              const widthPct = ((seg.endMin - seg.startMin) / MINUTES_PER_DAY) * 100;
              return (
                <div
                  key={`${idx}-${segIdx}`}
                  data-testid={`timeline-bar-${idx}-${segIdx}`}
                  title={spec}
                  onPointerEnter={() => interactive && onHoverIndexChange?.(idx)}
                  onPointerLeave={() => interactive && !dragState && onHoverIndexChange?.(null)}
                  onPointerDown={(e) => startBarDrag(e, idx, 'move')}
                  style={{ left: `${leftPct}%`, width: `${Math.max(widthPct, 1)}%` }}
                  className={[
                    'group absolute top-1 bottom-1 rounded-[6px] transition-[opacity,box-shadow]',
                    interactive ? 'cursor-grab active:cursor-grabbing' : '',
                    isHighlighted
                      ? 'bg-[var(--accent)] opacity-100 ring-2 ring-[var(--accent-soft)] z-10'
                      : 'bg-[var(--accent)]/80 hover:bg-[var(--accent)] opacity-90',
                  ].join(' ')}
                >
                  {interactive && seg.isStartEdge ? (
                    <div
                      data-testid={`timeline-handle-start-${idx}`}
                      aria-label={`Adjust start of window ${idx + 1}`}
                      onPointerDown={(e) => startBarDrag(e, idx, 'resize-start')}
                      className="absolute left-0 top-0 bottom-0 w-2 -ml-0.5 cursor-ew-resize flex items-center justify-center"
                    >
                      <span className="w-0.5 h-3.5 rounded-full bg-[var(--accent-ink)]/85 group-hover:bg-[var(--accent-ink)]" />
                    </div>
                  ) : null}

                  {interactive && seg.isEndEdge ? (
                    <div
                      data-testid={`timeline-handle-end-${idx}`}
                      aria-label={`Adjust end of window ${idx + 1}`}
                      onPointerDown={(e) => startBarDrag(e, idx, 'resize-end')}
                      className="absolute right-0 top-0 bottom-0 w-2 -mr-0.5 cursor-ew-resize flex items-center justify-center"
                    >
                      <span className="w-0.5 h-3.5 rounded-full bg-[var(--accent-ink)]/85 group-hover:bg-[var(--accent-ink)]" />
                    </div>
                  ) : null}
                </div>
              );
            });
          })}

          {/* Drag-to-paint preview */}
          {paintPreviewSegments.map((seg, segIdx) => {
            const leftPct = (seg.startMin / MINUTES_PER_DAY) * 100;
            const widthPct = ((seg.endMin - seg.startMin) / MINUTES_PER_DAY) * 100;
            return (
              <div
                key={`paint-${segIdx}`}
                style={{ left: `${leftPct}%`, width: `${Math.max(widthPct, 1)}%` }}
                className="absolute top-1 bottom-1 rounded-[6px] bg-[var(--accent)]/50 border border-dashed border-[var(--accent)] pointer-events-none z-10"
              />
            );
          })}
        </div>
      </div>

      <div className="flex justify-between text-[10px] font-mono text-[var(--ink-muted)] leading-none">
        {HOUR_TICKS.map((hr) => (
          <span key={hr}>{`${pad2(hr)}:00`}</span>
        ))}
      </div>
    </div>
  );
}

function splitWindowParts(spec: string): { start: string; end: string } {
  const parsed = parseWindowRange(spec);
  if (!parsed) return { start: '09:00', end: '17:00' };
  return {
    start: formatMinutes(parsed.startMin),
    end: formatMinutes(parsed.endMin),
  };
}

function pickDefaultNewWindow(existing: string[]): string {
  const preferred = '09:00-17:00';
  if (!existing.includes(preferred)) return preferred;
  const parsed = existing.map(parseWindowRange).filter((r): r is MinuteRange => r !== null);
  for (let start = 9 * 60; start < 22 * 60; start += 120) {
    const end = wrapMinutes(start + 120);
    const overlaps = parsed.some((r) => {
      if (r.startMin < r.endMin) {
        return start < r.endMin && end > r.startMin;
      }
      return true;
    });
    if (!overlaps) {
      return formatWindowRange(start, end);
    }
  }
  return preferred;
}

export function AvailabilityWindowsEditor({
  windows,
  onChange,
  disabled = false,
}: {
  windows: string[];
  onChange: (next: string[]) => void;
  disabled?: boolean;
}) {
  const [hoveredIndex, setHoveredIndex] = useState<number | null>(null);
  const rowSeqRef = useRef(0);
  const rowIdsRef = useRef<string[]>([]);

  while (rowIdsRef.current.length < windows.length) {
    rowIdsRef.current.push(`avail-row-${++rowSeqRef.current}`);
  }
  if (rowIdsRef.current.length > windows.length) {
    rowIdsRef.current = rowIdsRef.current.slice(0, windows.length);
  }

  const handleTimelineChange = (next: string[]) => {
    if (next.length > rowIdsRef.current.length) {
      while (rowIdsRef.current.length < next.length) {
        rowIdsRef.current.push(`avail-row-${++rowSeqRef.current}`);
      }
    }
    onChange(next);
  };

  const handleAddWindow = () => {
    const nextSpec = pickDefaultNewWindow(windows);
    rowIdsRef.current.push(`avail-row-${++rowSeqRef.current}`);
    onChange([...windows, nextSpec]);
  };

  const handleRemoveWindow = (idx: number) => {
    rowIdsRef.current.splice(idx, 1);
    onChange(windows.filter((_, i) => i !== idx));
    if (hoveredIndex === idx) setHoveredIndex(null);
  };

  const handleUpdateWindow = (idx: number, nextSpec: string) => {
    const next = [...windows];
    next[idx] = nextSpec;
    onChange(next);
  };

  return (
    <div className="space-y-3 w-full">
      <AvailabilityTimeline
        windows={windows}
        disabled={disabled}
        highlightedIndex={hoveredIndex}
        onHoverIndexChange={setHoveredIndex}
        onChange={handleTimelineChange}
      />

      <div className="space-y-2">
        {windows.map((win, idx) => {
          const rowKey = rowIdsRef.current[idx];
          const { start, end } = splitWindowParts(win);
          const span = formatWindowSpan(win);
          const isHighlighted = hoveredIndex === idx;

          return (
            <div
              key={rowKey}
              data-testid={`availability-row-${idx}`}
              onMouseEnter={() => setHoveredIndex(idx)}
              onMouseLeave={() => setHoveredIndex((prev) => (prev === idx ? null : prev))}
              className={[
                'flex flex-wrap items-center gap-2 px-2 py-1.5 -mx-2 rounded-[var(--radius-ctrl)] transition-colors',
                isHighlighted ? 'bg-[var(--accent-soft)]/35 ring-1 ring-[var(--accent)]/35' : '',
              ].join(' ')}
            >
              <TimePicker24h
                ariaLabel={`Window ${idx + 1} start`}
                value={start}
                disabled={disabled}
                onChange={(nextStart) => handleUpdateWindow(idx, `${nextStart}-${end}`)}
              />

              <span className="text-xs font-mono text-[var(--ink-muted)] select-none">–</span>

              <TimePicker24h
                ariaLabel={`Window ${idx + 1} end`}
                value={end}
                disabled={disabled}
                onChange={(nextEnd) => handleUpdateWindow(idx, `${start}-${nextEnd}`)}
              />

              <span
                className={[
                  'inline-flex items-center px-2 py-0.5 rounded-[var(--radius-pill)] font-mono text-[11px] leading-tight select-none',
                  !span.valid
                    ? 'bg-[var(--warn-bg)] text-[var(--warn-ink)] border border-[var(--warn-border)]'
                    : span.overnight
                      ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)]'
                      : 'bg-[var(--surface-subtle)] text-[var(--ink-muted)]',
                ].join(' ')}
              >
                {span.label}
              </span>

              {windows.length > 1 ? (
                <Button
                  variant="ghost"
                  size="sm"
                  disabled={disabled}
                  aria-label={`Remove window ${win}`}
                  onClick={() => handleRemoveWindow(idx)}
                >
                  <Trash2 className="w-3.5 h-3.5" />
                </Button>
              ) : null}
            </div>
          );
        })}
      </div>

      <div>
        <Button
          variant="secondary"
          size="sm"
          disabled={disabled}
          onClick={handleAddWindow}
          icon={<Plus className="w-3.5 h-3.5" />}
        >
          Add window
        </Button>
      </div>
    </div>
  );
}
