import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ChevronDown,
  ChevronRight,
  Dice5,
  RefreshCw,
  RotateCcw,
  Save,
  Sparkles,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type {
  FieldProvenance,
  JsonValue,
  PacingAutoFitResponse,
  PacingEcdfPoint,
  PacingScopeType,
  PacingSimulateResponse,
} from '../../api/types';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  Modal,
  SegmentedTabs,
  Select,
  SubtlePanel,
  type SelectOption,
} from '../../ui/primitives';
import { EcdfChart } from './EcdfChart';
import {
  ALL_PROMOTED_FOCUS_FIELDS,
  delaySecToSlider,
  eagernessToOverrides,
  engagementToOverrides,
  formatDurationSec,
  formatHumanLatency,
  parseDurationToSec,
  sliderToDelaySec,
} from './pacingMacros';
import { QuantileRegimeStrip } from './QuantileRegimeStrip';
import { TimelineInspector } from './TimelineInspector';

export interface PacingWorkbenchProps {
  scopeType: PacingScopeType;
  scopeKey: string;
  title: string;
  subtitle?: string;
  fields: FieldProvenance[];
  defaultsFields?: FieldProvenance[];
  onSaved: () => Promise<void>;
}

type LookbackOption = '30' | '90' | '180' | 'all';

const LOOKBACK_TABS: { id: LookbackOption; label: string }[] = [
  { id: '30', label: '30d' },
  { id: '90', label: '90d' },
  { id: '180', label: '180d' },
  { id: 'all', label: 'All' },
];

const EARLY_READ_OPTIONS: SelectOption[] = [
  { value: 'never', label: 'never' },
  { value: 'in_chat_only', label: 'in_chat_only' },
  { value: 'always_after_media_gate', label: 'always_after_media_gate' },
];

const MAX_COLD_MIN_SEC = 1800; // 30m
const MAX_COLD_MAX_SEC = 21600; // 6h

function formatLeafValue(val: JsonValue | undefined): string {
  if (val === undefined || val === null) return '—';
  if (Array.isArray(val)) return val.join(', ');
  return String(val);
}

/**
 * 3-Tier Interactive Pacing Curve Fitting & Auto-Fit Workbench (ADR 0008 §3–§4).
 */
export function PacingWorkbench({
  scopeType,
  scopeKey,
  title,
  subtitle,
  fields,
  defaultsFields,
  onSaved,
}: PacingWorkbenchProps) {
  const isGlobal = scopeType === 'defaults';
  const isContact = scopeType === 'chat';

  const savedByPath = useMemo(() => {
    const map = new Map<string, JsonValue | undefined>();
    for (const f of fields) {
      map.set(f.field_path, f.effective_value);
    }
    return map;
  }, [fields]);

  const maxHoldSec = useMemo(() => {
    const raw =
      defaultsFields?.find((f) => f.field_path === 'focus.max_hold')?.effective_value ??
      savedByPath.get('focus.max_hold');
    return parseDurationToSec(raw, 240);
  }, [defaultsFields, savedByPath]);

  const [lookback, setLookback] = useState<LookbackOption>('90');
  const [seed, setSeed] = useState<number>(42);
  const [candidateOverrides, setCandidateOverrides] = useState<Record<string, JsonValue>>({});

  // Human-concept slider state synced from backend current_macros or user drags
  const [engagement, setEngagement] = useState<number>(50);
  const [eagerness, setEagerness] = useState<number>(50);
  const [coldMinSec, setColdMinSec] = useState<number>(() =>
    parseDurationToSec(savedByPath.get('pickup_curve.min_delay'), 30),
  );
  const [coldMaxSec, setColdMaxSec] = useState<number>(() =>
    parseDurationToSec(savedByPath.get('pickup_curve.max_delay'), 1200),
  );
  const [customRawMix, setCustomRawMix] = useState<boolean>(false);
  const [fitFocusOnContact, setFitFocusOnContact] = useState<boolean>(false);

  const [simResult, setSimResult] = useState<PacingSimulateResponse | null>(null);
  const [simLoading, setSimLoading] = useState<boolean>(false);
  const [simError, setSimError] = useState<string | null>(null);

  const [autoFitResult, setAutoFitResult] = useState<PacingAutoFitResponse | null>(null);
  const [beforeAutoFitEcdf, setBeforeAutoFitEcdf] = useState<PacingEcdfPoint[] | null>(null);
  const [autoFitBusy, setAutoFitBusy] = useState<boolean>(false);

  const [showAdvanced, setShowAdvanced] = useState<boolean>(false);
  const [showTimeline, setShowTimeline] = useState<boolean>(false);
  const [traceChatId, setTraceChatId] = useState<number | null>(null);

  const [saveModalOpen, setSaveModalOpen] = useState<boolean>(false);
  const [saving, setSaving] = useState<boolean>(false);
  const [saveError, setSaveError] = useState<string | null>(null);
  const [saveSuccess, setSaveSuccess] = useState<string | null>(null);

  const requestSeqRef = useRef(0);
  const macrosInitializedRef = useRef(false);

  // Reset local state cleanly when scope changes
  useEffect(() => {
    macrosInitializedRef.current = false;
    setCandidateOverrides({});
    setAutoFitResult(null);
    setBeforeAutoFitEcdf(null);
    setSaveError(null);
    setSaveSuccess(null);
    setTraceChatId(null);
    setColdMinSec(parseDurationToSec(savedByPath.get('pickup_curve.min_delay'), 30));
    setColdMaxSec(parseDurationToSec(savedByPath.get('pickup_curve.max_delay'), 1200));
  }, [scopeType, scopeKey, savedByPath]);

  const lookbackDaysParam = lookback === 'all' ? null : Number(lookback);

  const runSimulation = useCallback(
    async (opts: {
      overrides: Record<string, JsonValue>;
      refreshHistory?: boolean;
      includeTrace?: boolean;
      nextSeed?: number;
      nextTraceChatId?: number | null;
    }) => {
      const seq = ++requestSeqRef.current;
      setSimLoading(true);
      setSimError(null);
      try {
        const res = await adminApi.simulatePacing({
          scope_type: scopeType,
          scope_key: scopeKey,
          lookback_days: lookbackDaysParam,
          seed: opts.nextSeed ?? seed,
          pool_seeds: 5,
          candidate_overrides: opts.overrides,
          include_trace: opts.includeTrace ?? showTimeline,
          trace_chat_id: opts.nextTraceChatId !== undefined ? opts.nextTraceChatId : traceChatId,
          refresh_history: opts.refreshHistory ?? false,
        });
        if (seq !== requestSeqRef.current) return;
        setSimResult(res);
        if (!macrosInitializedRef.current) {
          macrosInitializedRef.current = true;
          setEngagement(Math.round(res.current_macros.engagement));
          setEagerness(Math.round(res.current_macros.eagerness));
          setCustomRawMix(res.current_macros.custom_raw_mix);
          if (res.current_macros.cold_min_delay_sec != null) {
            setColdMinSec(Math.round(res.current_macros.cold_min_delay_sec));
          }
          if (res.current_macros.cold_max_delay_sec != null) {
            setColdMaxSec(Math.round(res.current_macros.cold_max_delay_sec));
          }
        }
      } catch (err) {
        if (seq !== requestSeqRef.current) return;
        setSimError(err instanceof AdminApiError ? err.message : 'Failed to run pacing simulation');
      } finally {
        if (seq === requestSeqRef.current) {
          setSimLoading(false);
        }
      }
    },
    [scopeType, scopeKey, lookbackDaysParam, seed, showTimeline, traceChatId],
  );

  // Debounced simulation on candidate override / lookback / seed / timeline toggle changes
  useEffect(() => {
    const hasDraft = Object.keys(candidateOverrides).length > 0;
    const delayMs = hasDraft ? 160 : 0;
    const timer = window.setTimeout(() => {
      void runSimulation({ overrides: candidateOverrides });
    }, delayMs);
    return () => window.clearTimeout(timer);
  }, [candidateOverrides, runSimulation]);

  const handleEngagementChange = (nextVal: number) => {
    setEngagement(nextVal);
    setCustomRawMix(false);
    setAutoFitResult(null);
    setBeforeAutoFitEcdf(null);
    setSaveSuccess(null);
    const mapped = engagementToOverrides(nextVal, maxHoldSec);
    setCandidateOverrides((prev) => ({ ...prev, ...mapped }));
  };

  const handleEagernessChange = (nextVal: number) => {
    setEagerness(nextVal);
    setCustomRawMix(false);
    setAutoFitResult(null);
    setBeforeAutoFitEcdf(null);
    setSaveSuccess(null);
    const mapped = eagernessToOverrides(nextVal);
    setCandidateOverrides((prev) => ({ ...prev, ...mapped }));
  };

  const handleColdMinChange = (nextSec: number) => {
    const safeMax = Math.max(nextSec, coldMaxSec);
    setColdMinSec(nextSec);
    setColdMaxSec(safeMax);
    setAutoFitResult(null);
    setBeforeAutoFitEcdf(null);
    setSaveSuccess(null);
    setCandidateOverrides((prev) => ({
      ...prev,
      'pickup_curve.min_delay': formatDurationSec(nextSec),
      'pickup_curve.max_delay': formatDurationSec(safeMax),
    }));
  };

  const handleColdMaxChange = (nextSec: number) => {
    const safeMin = Math.min(coldMinSec, nextSec);
    setColdMinSec(safeMin);
    setColdMaxSec(nextSec);
    setAutoFitResult(null);
    setBeforeAutoFitEcdf(null);
    setSaveSuccess(null);
    setCandidateOverrides((prev) => ({
      ...prev,
      'pickup_curve.min_delay': formatDurationSec(safeMin),
      'pickup_curve.max_delay': formatDurationSec(nextSec),
    }));
  };

  const handleAutoFit = async () => {
    setAutoFitBusy(true);
    setSimError(null);
    setSaveSuccess(null);
    try {
      const res = await adminApi.autoFitPacing({
        scope_type: scopeType,
        scope_key: scopeKey,
        lookback_days: lookbackDaysParam,
        seed,
        pool_seeds: 8,
        candidate_overrides: candidateOverrides,
        fit_focus: isContact ? fitFocusOnContact : undefined,
      });
      setAutoFitResult(res);
      setBeforeAutoFitEcdf(res.ecdf_before.simulated);
      setEngagement(Math.round(res.proposed_macros.engagement));
      setEagerness(Math.round(res.proposed_macros.eagerness));
      setCustomRawMix(res.proposed_macros.custom_raw_mix);
      if (res.proposed_macros.cold_min_delay_sec != null) {
        setColdMinSec(Math.round(res.proposed_macros.cold_min_delay_sec));
      }
      if (res.proposed_macros.cold_max_delay_sec != null) {
        setColdMaxSec(Math.round(res.proposed_macros.cold_max_delay_sec));
      }
      setCandidateOverrides((prev) => ({ ...prev, ...res.proposed_overrides }));
    } catch (err) {
      setSimError(err instanceof AdminApiError ? err.message : 'Auto-fit failed');
    } finally {
      setAutoFitBusy(false);
    }
  };

  const handleResetDraft = () => {
    macrosInitializedRef.current = false;
    setCandidateOverrides({});
    setAutoFitResult(null);
    setBeforeAutoFitEcdf(null);
    setSaveError(null);
    setSaveSuccess(null);
  };

  // Compute exact changed leaf diffs vs current saved values
  const pendingDiffs = useMemo(() => {
    return Object.entries(candidateOverrides)
      .map(([path, nextVal]) => ({
        path,
        oldVal: savedByPath.get(path),
        newVal: nextVal,
      }))
      .filter((entry) => JSON.stringify(entry.oldVal) !== JSON.stringify(entry.newVal));
  }, [candidateOverrides, savedByPath]);

  const handleConfirmSave = async () => {
    if (pendingDiffs.length === 0) return;
    setSaving(true);
    setSaveError(null);
    try {
      const fieldsPayload: Record<string, JsonValue> = {};
      for (const diff of pendingDiffs) {
        fieldsPayload[diff.path] = diff.newVal;
      }
      await adminApi.patchPolicyScope(scopeType, scopeKey, { fields: fieldsPayload });
      setSaveModalOpen(false);
      setCandidateOverrides({});
      setAutoFitResult(null);
      setBeforeAutoFitEcdf(null);
      macrosInitializedRef.current = false;
      setSaveSuccess(`Saved ${pendingDiffs.length} pacing override${pendingDiffs.length === 1 ? '' : 's'}.`);
      await onSaved();
    } catch (err) {
      setSaveError(err instanceof AdminApiError ? err.message : 'Failed to save pacing overrides');
    } finally {
      setSaving(false);
    }
  };

  const effectiveEarlyRead = String(
    candidateOverrides['early_read_before_llm'] ??
      savedByPath.get('early_read_before_llm') ??
      'in_chat_only',
  );
  const effectivePatience = Number(
    candidateOverrides['typing_patience'] ?? savedByPath.get('typing_patience') ?? 0.65,
  );
  const availabilityWindows = (savedByPath.get(
    isGlobal ? 'availability_windows' : 'pickup_curve.availability_windows',
  ) ?? []) as JsonValue[];

  const sample = simResult?.sample_summary;
  const sufficiency = simResult?.sufficiency;
  const canAutoFit = (sample?.clean_reply_pairs ?? 0) >= 1 && !autoFitBusy;

  const rawInspectFields = useMemo(() => {
    const paths: string[] = isGlobal
      ? [...ALL_PROMOTED_FOCUS_FIELDS]
      : ['pickup_curve.min_delay', 'pickup_curve.max_delay', ...ALL_PROMOTED_FOCUS_FIELDS];
    return paths.map((path) => ({
      path,
      saved: savedByPath.get(path),
      current: candidateOverrides[path] ?? savedByPath.get(path),
      dirty: candidateOverrides[path] !== undefined && JSON.stringify(candidateOverrides[path]) !== JSON.stringify(savedByPath.get(path)),
    }));
  }, [isGlobal, savedByPath, candidateOverrides]);

  return (
    <div className="space-y-4">
      {/* Header & Top Toolbar */}
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="space-y-1">
          <h2 className="text-base font-semibold tracking-tight">{title}</h2>
          {subtitle ? <p className="text-xs text-[var(--ink-muted)]">{subtitle}</p> : null}
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <SegmentedTabs
            options={LOOKBACK_TABS}
            value={lookback}
            onChange={(next) => {
              setLookback(next);
              setAutoFitResult(null);
              setBeforeAutoFitEcdf(null);
            }}
            ariaLabel="History lookback window"
          />
          <Button
            variant="secondary"
            size="sm"
            icon={<RefreshCw className={['w-3.5 h-3.5', simLoading ? 'animate-spin' : ''].join(' ')} />}
            disabled={simLoading}
            onClick={() => void runSimulation({ overrides: candidateOverrides, refreshHistory: true })}
          >
            Refresh History
          </Button>
          <Button
            variant="ghost"
            size="sm"
            icon={<Dice5 className="w-3.5 h-3.5" />}
            disabled={simLoading}
            onClick={() => setSeed((s) => (s % 997) + 1)}
            title="Re-roll simulation RNG seed"
          >
            Seed {seed}
          </Button>
        </div>
      </div>

      {/* Telemetry Pills */}
      {sample ? (
        <div className="flex flex-wrap items-center gap-2 text-xs">
          <Badge tone="neutral" mono>
            {sample.chats_with_clean_history} chat{sample.chats_with_clean_history === 1 ? '' : 's'}
          </Badge>
          <Badge tone="neutral" mono>
            {sample.clean_human_sessions} clean human sessions
          </Badge>
          <Badge tone="ok" mono>
            {sample.clean_reply_pairs} human reply pairs
          </Badge>
          {sample.excluded_daemon_sessions > 0 ? (
            <Badge tone="warn" mono>
              {sample.excluded_daemon_sessions} daemon sessions excluded
            </Badge>
          ) : null}
          {sample.truncated ? <Badge tone="neutral">history window capped</Badge> : null}
        </div>
      ) : null}

      {/* Advisory Banners */}
      {simError ? <Banner tone="danger">{simError}</Banner> : null}
      {saveSuccess ? <Banner tone="ok">{saveSuccess}</Banner> : null}

      {sample?.used_untagged_fallback && sample.fallback_message ? (
        <Banner tone="info">{sample.fallback_message}</Banner>
      ) : null}

      {sufficiency && sufficiency.level !== 'good' && sufficiency.warning_message ? (
        <Banner tone="warn">
          <div className="space-y-1">
            <div>{sufficiency.warning_message}</div>
            {sample && sample.excluded_daemon_sessions > 0 && lookback !== 'all' ? (
              <div className="text-[11px] opacity-90">
                Tip: {sample.excluded_daemon_sessions} session
                {sample.excluded_daemon_sessions === 1 ? ' was' : 's were'} excluded due to Envoy daemon
                replies — try widening the lookback window (180d or All) to include pre-Envoy history.
              </div>
            ) : null}
          </div>
        </Banner>
      ) : null}

      {/* Main 2-column Workbench Grid */}
      <div className="grid grid-cols-1 xl:grid-cols-12 gap-4 items-start">
        {/* Controls Column */}
        <Card className="xl:col-span-5">
          <CardHeader
            title="Human-Concept Controls"
            description={
              isGlobal
                ? 'Tunes shared attention & dwell baseline (defaults.focus.*).'
                : 'Tunes cold pickup range and optional per-scope engagement/eagerness.'
            }
            actions={
              pendingDiffs.length > 0 ? (
                <Badge tone="override" mono>
                  {pendingDiffs.length} unsaved
                </Badge>
              ) : null
            }
          />
          <CardBody className="space-y-4">
            {/* Cold Pickup Range (Profile & Contact) */}
            {!isGlobal ? (
              <div className="space-y-3 pb-3 border-b border-[var(--border-subtle)]">
                <div className="flex items-center justify-between">
                  <span className="text-xs font-semibold text-[var(--ink-primary)]">
                    Cold Pickup Range
                  </span>
                  <span className="text-xs font-mono text-[var(--accent)]">
                    {formatHumanLatency(coldMinSec)} – {formatHumanLatency(coldMaxSec)}
                  </span>
                </div>

                <div className="space-y-1">
                  <div className="flex justify-between text-[11px] text-[var(--ink-muted)]">
                    <label htmlFor="pacing-cold-min">Fastest cold pickup (min_delay)</label>
                    <span className="font-mono">{formatDurationSec(coldMinSec)}</span>
                  </div>
                  <input
                    id="pacing-cold-min"
                    type="range"
                    min={0}
                    max={1000}
                    value={delaySecToSlider(coldMinSec, MAX_COLD_MIN_SEC)}
                    onChange={(e) =>
                      handleColdMinChange(sliderToDelaySec(Number(e.target.value), MAX_COLD_MIN_SEC))
                    }
                    className="w-full accent-[var(--accent)] cursor-pointer"
                  />
                </div>

                <div className="space-y-1">
                  <div className="flex justify-between text-[11px] text-[var(--ink-muted)]">
                    <label htmlFor="pacing-cold-max">Slowest cold pickup (max_delay)</label>
                    <span className="font-mono">{formatDurationSec(coldMaxSec)}</span>
                  </div>
                  <input
                    id="pacing-cold-max"
                    type="range"
                    min={0}
                    max={1000}
                    value={delaySecToSlider(coldMaxSec, MAX_COLD_MAX_SEC)}
                    onChange={(e) =>
                      handleColdMaxChange(sliderToDelaySec(Number(e.target.value), MAX_COLD_MAX_SEC))
                    }
                    className="w-full accent-[var(--accent)] cursor-pointer"
                  />
                </div>
              </div>
            ) : null}

            {/* Chat Engagement / Stickiness */}
            <div className="space-y-1.5">
              <div className="flex items-center justify-between gap-2">
                <label
                  htmlFor="pacing-engagement"
                  className="text-xs font-semibold text-[var(--ink-primary)]"
                >
                  Chat Engagement / Stickiness
                </label>
                <div className="flex items-center gap-1.5">
                  {customRawMix ? <Badge tone="warn">Custom raw mix</Badge> : null}
                  <span className="text-xs font-mono text-[var(--accent)]">{engagement}%</span>
                </div>
              </div>
              <p className="text-[11px] text-[var(--ink-muted)]">
                How long you linger inside a chat and stay locked into an active back-and-forth.
              </p>
              <input
                id="pacing-engagement"
                type="range"
                min={0}
                max={100}
                value={engagement}
                onChange={(e) => handleEngagementChange(Number(e.target.value))}
                className="w-full accent-[var(--accent)] cursor-pointer"
              />
              <div className="flex justify-between text-[10px] text-[var(--ink-muted)]">
                <span>Quick exit</span>
                <span>Balanced (50%)</span>
                <span>Glued in chat</span>
              </div>
            </div>

            {/* Warm-Up Eagerness */}
            <div className="space-y-1.5">
              <div className="flex items-center justify-between gap-2">
                <label
                  htmlFor="pacing-eagerness"
                  className="text-xs font-semibold text-[var(--ink-primary)]"
                >
                  Warm-Up Eagerness
                </label>
                <span className="text-xs font-mono text-[var(--accent)]">{eagerness}%</span>
              </div>
              <p className="text-[11px] text-[var(--ink-muted)]">
                How steeply replies speed up once a conversation warms up.
              </p>
              <input
                id="pacing-eagerness"
                type="range"
                min={0}
                max={100}
                value={eagerness}
                onChange={(e) => handleEagernessChange(Number(e.target.value))}
                className="w-full accent-[var(--accent)] cursor-pointer"
              />
              <div className="flex justify-between text-[10px] text-[var(--ink-muted)]">
                <span>Relaxed</span>
                <span>Balanced (50%)</span>
                <span>Rapid-fire</span>
              </div>
            </div>

            {/* Manual context controls */}
            <div className="pt-3 border-t border-[var(--border-subtle)] grid grid-cols-1 sm:grid-cols-2 gap-3">
              {!isGlobal ? (
                <div className="space-y-1">
                  <label
                    htmlFor="pacing-early-read"
                    className="block text-[11px] font-medium text-[var(--ink-primary)]"
                  >
                    Early Read Receipts
                  </label>
                  <Select
                    id="pacing-early-read"
                    ariaLabel="Early read before LLM"
                    value={effectiveEarlyRead}
                    options={EARLY_READ_OPTIONS}
                    onChange={(next) =>
                      setCandidateOverrides((prev) => ({ ...prev, early_read_before_llm: next }))
                    }
                    className="w-full"
                  />
                </div>
              ) : null}

              <div className="space-y-1">
                <div className="flex justify-between text-[11px]">
                  <label
                    htmlFor="pacing-typing-patience"
                    className="font-medium text-[var(--ink-primary)]"
                  >
                    Typing Patience
                  </label>
                  <span className="font-mono text-[var(--ink-muted)]">
                    {Math.round(effectivePatience * 100)}%
                  </span>
                </div>
                <input
                  id="pacing-typing-patience"
                  type="range"
                  min={0}
                  max={100}
                  value={Math.round(effectivePatience * 100)}
                  onChange={(e) =>
                    setCandidateOverrides((prev) => ({
                      ...prev,
                      typing_patience: Number((Number(e.target.value) / 100).toFixed(2)),
                    }))
                  }
                  className="w-full accent-[var(--accent)] cursor-pointer"
                />
              </div>

              {Array.isArray(availabilityWindows) && availabilityWindows.length > 0 ? (
                <div className="sm:col-span-2 text-[11px] text-[var(--ink-muted)] flex flex-wrap items-center gap-1.5">
                  <span>Active hours:</span>
                  {availabilityWindows.map((w, i) => (
                    <Badge key={i} tone="neutral" mono>
                      {String(w)}
                    </Badge>
                  ))}
                </div>
              ) : null}
            </div>

            {/* Auto-Fit & Save Action Bar */}
            <div className="pt-3 border-t border-[var(--border-subtle)] space-y-2.5">
              {isContact ? (
                <label className="flex items-center gap-2 text-xs text-[var(--ink-muted)] cursor-pointer select-none">
                  <input
                    type="checkbox"
                    checked={fitFocusOnContact}
                    onChange={(e) => setFitFocusOnContact(e.target.checked)}
                    className="accent-[var(--accent)]"
                  />
                  <span>Also tune Engagement &amp; Eagerness (4D — best with ≥40 replies)</span>
                </label>
              ) : null}

              <div className="flex flex-wrap items-center gap-2">
                <Button
                  variant="secondary"
                  size="sm"
                  icon={<Sparkles className="w-3.5 h-3.5" />}
                  loading={autoFitBusy}
                  disabled={!canAutoFit}
                  onClick={() => void handleAutoFit()}
                >
                  Auto-Fit Preview
                </Button>
                <Button
                  variant="ghost"
                  size="sm"
                  icon={<RotateCcw className="w-3.5 h-3.5" />}
                  disabled={pendingDiffs.length === 0 && !autoFitResult}
                  onClick={handleResetDraft}
                >
                  Reset Draft
                </Button>
                <Button
                  variant="primary"
                  size="sm"
                  icon={<Save className="w-3.5 h-3.5" />}
                  disabled={pendingDiffs.length === 0}
                  onClick={() => {
                    setSaveError(null);
                    setSaveModalOpen(true);
                  }}
                >
                  Save Overrides
                </Button>
              </div>

              {autoFitResult ? (
                <SubtlePanel className="p-2.5 text-[11px] font-mono flex flex-wrap items-center justify-between gap-2">
                  <span className="text-[var(--ok-ink)] font-semibold">
                    Auto-Fit preview ready ({autoFitResult.evaluations} evals ·{' '}
                    {autoFitResult.duration_ms}ms)
                  </span>
                  <span className="text-[var(--ink-muted)]">
                    KS {autoFitResult.before_metrics.ks_distance.toFixed(3)} →{' '}
                    <strong className="text-[var(--ink-primary)]">
                      {autoFitResult.after_metrics.ks_distance.toFixed(3)}
                    </strong>
                  </span>
                </SubtlePanel>
              ) : null}
            </div>

            {/* Expandable Advanced / Raw Fields Drawer */}
            <div className="pt-2 border-t border-[var(--border-subtle)]">
              <button
                type="button"
                onClick={() => setShowAdvanced((v) => !v)}
                className="inline-flex items-center gap-1.5 text-xs font-medium text-[var(--ink-muted)] hover:text-[var(--ink-primary)] cursor-pointer"
              >
                {showAdvanced ? (
                  <ChevronDown className="w-3.5 h-3.5" />
                ) : (
                  <ChevronRight className="w-3.5 h-3.5" />
                )}
                <span>Advanced / Raw Parameters ({rawInspectFields.length})</span>
              </button>
              {showAdvanced ? (
                <div className="mt-2.5 space-y-1.5 text-[11px] font-mono">
                  {rawInspectFields.map((item) => (
                    <div
                      key={item.path}
                      className="flex items-center justify-between gap-2 py-1 px-2 rounded bg-[var(--surface-subtle)]"
                    >
                      <span className="text-[var(--ink-muted)] truncate">{item.path}</span>
                      <span
                        className={
                          item.dirty
                            ? 'text-[var(--override-ink)] font-semibold'
                            : 'text-[var(--ink-primary)]'
                        }
                      >
                        {formatLeafValue(item.current)}
                      </span>
                    </div>
                  ))}
                </div>
              ) : null}
            </div>
          </CardBody>
        </Card>

        {/* ECDF & Quantiles Column */}
        <Card className="xl:col-span-7">
          <CardHeader
            title="Reply-Latency Fit (Pooled ECDF)"
            description="Compares clean human reply delays against 5-seed pooled simulation."
          />
          <CardBody className="space-y-4">
            <EcdfChart
              human={simResult?.ecdf.human ?? []}
              simulated={simResult?.ecdf.simulated ?? []}
              beforeAutoFit={beforeAutoFitEcdf}
              humanQuantiles={simResult?.human_quantiles}
              simulatedQuantiles={simResult?.simulated_quantiles}
              ksDistance={simResult?.ks_distance ?? 0}
              log10Wasserstein1={simResult?.log10_wasserstein1 ?? 0}
              loading={simLoading}
            />

            {simResult ? (
              <QuantileRegimeStrip
                humanQuantiles={simResult.human_quantiles}
                simulatedQuantiles={simResult.simulated_quantiles}
                regimeBreakdown={simResult.regime_breakdown}
                onlineDutyCycle={simResult.online_duty_cycle}
              />
            ) : null}
          </CardBody>
        </Card>
      </div>

      {/* Single-Seed Timeline Inspector (Collapsible / On-Demand) */}
      <Card>
        <CardHeader
          title="Single-Seed Timeline Inspector"
          description="Inspect per-session peer bursts, human vs. simulated replies, continuous focus(t), and viewport holds."
          actions={
            <Button
              variant="secondary"
              size="sm"
              onClick={() => {
                const next = !showTimeline;
                setShowTimeline(next);
                if (next && !simResult?.trace) {
                  void runSimulation({ overrides: candidateOverrides, includeTrace: true });
                }
              }}
            >
              {showTimeline ? 'Hide Timeline' : 'Load Timeline'}
            </Button>
          }
        />
        {showTimeline ? (
          <CardBody>
            {simResult?.trace ? (
              <TimelineInspector
                trace={simResult.trace}
                selectedChatId={traceChatId}
                onSelectChatId={(nextId) => setTraceChatId(nextId)}
              />
            ) : (
              <div className="py-8 text-center text-xs text-[var(--ink-muted)]">
                {simLoading ? 'Loading single-seed timeline trace…' : 'No timeline trace loaded.'}
              </div>
            )}
          </CardBody>
        ) : null}
      </Card>

      {/* Save Confirmation Modal with Exact Canonical Leaf Diff */}
      <Modal
        open={saveModalOpen}
        onClose={() => setSaveModalOpen(false)}
        title={`Save pacing overrides to ${scopeType}:${scopeKey}?`}
        description="Commits only the changed canonical leaf paths into SQLite policy_overrides."
        footer={
          <>
            <Button variant="ghost" size="sm" onClick={() => setSaveModalOpen(false)}>
              Cancel
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={saving}
              onClick={() => void handleConfirmSave()}
            >
              Confirm &amp; Save
            </Button>
          </>
        }
      >
        <div className="space-y-3">
          {saveError ? <Banner tone="danger">{saveError}</Banner> : null}
          <div className="space-y-1.5 text-xs font-mono">
            {pendingDiffs.map((diff) => (
              <div
                key={diff.path}
                className="flex flex-wrap items-center justify-between gap-2 px-2.5 py-1.5 rounded bg-[var(--surface-subtle)]"
              >
                <span className="text-[var(--ink-primary)] font-medium">{diff.path}</span>
                <span className="text-[var(--ink-muted)]">
                  {formatLeafValue(diff.oldVal)} <span className="mx-1">→</span>{' '}
                  <strong className="text-[var(--override-ink)]">
                    {formatLeafValue(diff.newVal)}
                  </strong>
                </span>
              </div>
            ))}
          </div>
        </div>
      </Modal>
    </div>
  );
}
