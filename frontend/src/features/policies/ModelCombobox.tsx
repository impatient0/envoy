import {
  useCallback,
  useEffect,
  useId,
  useMemo,
  useRef,
  useState,
  type KeyboardEvent,
} from 'react';
import { AlertTriangle, Check, ChevronDown, RefreshCw } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type {
  ModelCatalogCapability,
  ModelCatalogEntry,
  ModelCatalogProviderStatus,
} from '../../api/types';
import { Button } from '../../ui/primitives';

type OptionPillTone = 'neutral' | 'stat' | 'override' | 'ok';

const OPTION_PILL_TONES: Record<OptionPillTone, string> = {
  neutral: 'bg-[var(--surface-subtle)] text-[var(--ink-muted)] border-[var(--border-subtle)]',
  stat: 'bg-[var(--surface-canvas)] text-[var(--ink-muted)] border-[var(--border-subtle)]',
  override: 'bg-[var(--override-bg)] text-[var(--override-ink)] border-[var(--override-border)]',
  ok: 'bg-[var(--ok-bg)] text-[var(--ok-ink)] border-[var(--ok-border)]',
};

function OptionPill({
  tone,
  mono = false,
  title,
  children,
}: {
  tone: OptionPillTone;
  mono?: boolean;
  title?: string;
  children: string;
}) {
  return (
    <span
      title={title}
      className={[
        'inline-flex items-center justify-center h-5 px-2 rounded-[var(--radius-pill)] border',
        'font-medium leading-none whitespace-nowrap select-none tabular-nums',
        mono ? 'font-mono text-[10px]' : 'text-[10.5px]',
        OPTION_PILL_TONES[tone],
      ].join(' ')}
    >
      {children}
    </span>
  );
}

export interface SentinelOption {
  value: string;
  label: string;
  description: string;
}

export interface ModelFieldConfig {
  sentinels: readonly SentinelOption[];
  defaultCapability?: ModelCatalogCapability;
  capabilityLabel?: string;
}

export const MODEL_FIELD_PATHS = new Set<string>([
  'model',
  'stt_model',
  'vision_summary_model',
  'semantic_classifier.model',
  'style_curator.model',
]);

export function getModelFieldConfig(fieldPath: string): ModelFieldConfig {
  switch (fieldPath) {
    case 'model':
      return {
        sentinels: [
          {
            value: 'none',
            label: 'none',
            description: 'No LLM completions (for ignore / observe_only profiles)',
          },
        ],
      };
    case 'stt_model':
      return {
        sentinels: [],
        defaultCapability: 'audio',
        capabilityLabel: 'Audio-capable',
      };
    case 'vision_summary_model':
      return {
        sentinels: [
          {
            value: 'same',
            label: 'same',
            description: 'Reuse the chat’s primary persona model',
          },
        ],
        defaultCapability: 'vision',
        capabilityLabel: 'Vision-capable',
      };
    case 'semantic_classifier.model':
      return {
        sentinels: [
          {
            value: '',
            label: '(blank)',
            description: 'Disable LLM semantic urgency & pacing classifier',
          },
        ],
      };
    case 'style_curator.model':
      return {
        sentinels: [
          {
            value: '',
            label: '(blank)',
            description: 'Disable async per-chat style curation',
          },
          {
            value: 'same',
            label: 'same',
            description: 'Inherit the contact’s primary persona model',
          },
        ],
      };
    default:
      return { sentinels: [] };
  }
}

function formatContextLength(tokens: number | null | undefined): string | null {
  if (!tokens || tokens <= 0) return null;
  if (tokens >= 1_000_000) {
    const rounded = Math.round((tokens / 1_000_000) * 10) / 10;
    return `${Number.isInteger(rounded) ? rounded : rounded.toFixed(1)}M ctx`;
  }
  if (tokens >= 1_000) {
    return `${Math.round(tokens / 1_000)}k ctx`;
  }
  return `${tokens} ctx`;
}

function formatPricePerMillion(
  prompt: number | null | undefined,
  completion: number | null | undefined,
): string | null {
  if (prompt === null || prompt === undefined) return null;
  const fmt = (v: number) => {
    if (v === 0) return '$0';
    if (v < 0.01) return `$${v.toFixed(3)}`;
    if (v < 10) return `$${v.toFixed(2)}`;
    return `$${v.toFixed(1)}`;
  };
  if (completion === null || completion === undefined) {
    return fmt(prompt);
  }
  return `${fmt(prompt)} / ${fmt(completion)}`;
}

type FlatOption =
  | { kind: 'sentinel'; sentinel: SentinelOption }
  | { kind: 'model'; entry: ModelCatalogEntry };

export interface ModelComboboxProps {
  fieldPath: string;
  value: string;
  disabled?: boolean;
  onChange: (nextValue: string) => void;
  className?: string;
}

/**
 * Search-as-you-type provider-backed Model Picker combobox (ADR 0019 §5).
 * Always permits arbitrary free-text slugs, pins per-field sentinel quick-picks,
 * applies soft capability filtering with a 1-click "Show all models" toggle,
 * and offers inline catalog refresh with per-provider status visibility.
 */
export function ModelCombobox({
  fieldPath,
  value,
  disabled = false,
  onChange,
  className = '',
}: ModelComboboxProps) {
  const config = useMemo(() => getModelFieldConfig(fieldPath), [fieldPath]);
  const sentinelValues = useMemo(
    () => new Set(config.sentinels.map((s) => s.value)),
    [config.sentinels],
  );

  const [open, setOpen] = useState(false);
  const [showAll, setShowAll] = useState(false);
  const [queryTerm, setQueryTerm] = useState('');
  const [models, setModels] = useState<ModelCatalogEntry[]>([]);
  const [providers, setProviders] = useState<ModelCatalogProviderStatus[]>([]);
  const [loading, setLoading] = useState(false);
  const [refreshing, setRefreshing] = useState(false);
  const [fetchError, setFetchError] = useState<string | null>(null);
  const [highlightedIdx, setHighlightedIdx] = useState(-1);

  const rootRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const requestSeqRef = useRef(0);
  const manualRefreshInFlightRef = useRef(false);
  const listboxId = useId();

  const activeCapability =
    config.defaultCapability && !showAll ? config.defaultCapability : undefined;

  const fetchCatalog = useCallback(
    async (q: string, capability: ModelCatalogCapability | undefined) => {
      const seq = ++requestSeqRef.current;
      setLoading(true);
      setFetchError(null);
      try {
        const res = await adminApi.getModels({ q, capability, limit: 50 });
        if (seq !== requestSeqRef.current) return;
        setModels(res.models);
        setProviders(res.providers);
        setRefreshing(res.refreshing);
      } catch (err) {
        if (seq !== requestSeqRef.current) return;
        setFetchError(err instanceof AdminApiError ? err.message : 'Failed to load model catalog');
      } finally {
        if (seq === requestSeqRef.current) {
          setLoading(false);
        }
      }
    },
    [],
  );

  // Debounced search-as-you-type while dropdown is open.
  useEffect(() => {
    if (!open || disabled) return;
    const timer = window.setTimeout(() => {
      void fetchCatalog(queryTerm, activeCapability);
    }, 150);
    return () => window.clearTimeout(timer);
  }, [open, disabled, queryTerm, activeCapability, fetchCatalog]);

  // Poll while a server-side lazy background refresh is in flight so newly fetched
  // models appear live and the Refresh spinner clears automatically.
  useEffect(() => {
    if (!open || disabled || !refreshing || loading || manualRefreshInFlightRef.current) {
      return;
    }
    const timer = window.setTimeout(() => {
      void fetchCatalog(queryTerm, activeCapability);
    }, 1000);
    return () => window.clearTimeout(timer);
  }, [open, disabled, refreshing, loading, queryTerm, activeCapability, fetchCatalog]);

  // Close popover on outside click.
  useEffect(() => {
    if (!open) return;
    const onMouseDown = (e: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    window.addEventListener('mousedown', onMouseDown);
    return () => window.removeEventListener('mousedown', onMouseDown);
  }, [open]);

  const flatOptions = useMemo<FlatOption[]>(() => {
    const out: FlatOption[] = [];
    for (const sentinel of config.sentinels) {
      out.push({ kind: 'sentinel', sentinel });
    }
    for (const entry of models) {
      out.push({ kind: 'model', entry });
    }
    return out;
  }, [config.sentinels, models]);

  useEffect(() => {
    if (!open) {
      setHighlightedIdx(-1);
    } else if (highlightedIdx >= flatOptions.length) {
      setHighlightedIdx(flatOptions.length > 0 ? 0 : -1);
    }
  }, [open, flatOptions.length, highlightedIdx]);

  const openDropdown = (initialQuery: string) => {
    if (disabled) return;
    setQueryTerm(initialQuery);
    setOpen(true);
  };

  const selectValue = (nextVal: string) => {
    onChange(nextVal);
    setOpen(false);
    setHighlightedIdx(-1);
  };

  const handleRefresh = async () => {
    if (disabled || refreshing) return;
    manualRefreshInFlightRef.current = true;
    setRefreshing(true);
    setFetchError(null);
    try {
      const res = await adminApi.refreshModels();
      setProviders(res.providers);
      await fetchCatalog(queryTerm, activeCapability);
    } catch (err) {
      setFetchError(err instanceof AdminApiError ? err.message : 'Failed to refresh model catalog');
    } finally {
      manualRefreshInFlightRef.current = false;
      setRefreshing(false);
    }
  };

  const handleKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (disabled) return;
    if (!open) {
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        e.preventDefault();
        openDropdown(sentinelValues.has(value.trim()) ? '' : value);
      }
      return;
    }

    switch (e.key) {
      case 'Escape':
        e.preventDefault();
        setOpen(false);
        break;
      case 'ArrowDown':
        e.preventDefault();
        if (flatOptions.length > 0) {
          setHighlightedIdx((prev) => (prev + 1) % flatOptions.length);
        }
        break;
      case 'ArrowUp':
        e.preventDefault();
        if (flatOptions.length > 0) {
          setHighlightedIdx((prev) => (prev <= 0 ? flatOptions.length - 1 : prev - 1));
        }
        break;
      case 'Enter':
        if (highlightedIdx >= 0 && highlightedIdx < flatOptions.length) {
          e.preventDefault();
          const opt = flatOptions[highlightedIdx];
          selectValue(opt.kind === 'sentinel' ? opt.sentinel.value : opt.entry.policy_value);
        }
        break;
    }
  };

  const failedProviders = providers.filter((p) => p.status === 'error');
  const configuredProviderCount = providers.filter((p) => p.configured || p.model_count > 0).length;
  const hasSearchQuery = queryTerm.trim().length > 0;
  const errorTooltip = failedProviders
    .map((p) => `${p.provider}: ${p.error ?? 'fetch failed'}`)
    .join('\n');

  const activeDescendantId =
    open && highlightedIdx >= 0 ? `${listboxId}-opt-${highlightedIdx}` : undefined;

  return (
    <div ref={rootRef} className={['relative w-full max-w-md', className].join(' ')}>
      <div className="relative flex items-center">
        <input
          ref={inputRef}
          type="text"
          role="combobox"
          aria-label={fieldPath}
          aria-expanded={open}
          aria-controls={listboxId}
          aria-autocomplete="list"
          aria-activedescendant={activeDescendantId}
          disabled={disabled}
          value={value}
          placeholder="Search or enter model slug…"
          onFocus={() => {
            if (!open) {
              openDropdown(sentinelValues.has(value.trim()) ? '' : value);
            }
          }}
          onChange={(e) => {
            const next = e.target.value;
            onChange(next);
            setQueryTerm(next);
            setHighlightedIdx(-1);
            if (!open) setOpen(true);
          }}
          onKeyDown={handleKeyDown}
          className={[
            'w-full h-9 pl-3 pr-8 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)]',
            'bg-[var(--surface-card)] text-sm font-mono text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)]/70',
            'focus:outline-none focus:border-[var(--accent)] focus:ring-2 focus:ring-[var(--accent-soft)]',
            'disabled:opacity-55 disabled:cursor-not-allowed transition-colors',
          ].join(' ')}
        />
        <button
          type="button"
          tabIndex={-1}
          disabled={disabled}
          aria-label={`Toggle model suggestions for ${fieldPath}`}
          onClick={() => {
            if (open) {
              setOpen(false);
            } else {
              openDropdown('');
              inputRef.current?.focus();
            }
          }}
          className="absolute right-1.5 p-1 rounded text-[var(--ink-muted)] hover:text-[var(--ink-primary)] disabled:opacity-40 cursor-pointer"
        >
          <ChevronDown
            className={`w-4 h-4 transition-transform duration-150 ${open ? 'rotate-180' : ''}`}
          />
        </button>
      </div>

      {open && !disabled ? (
        <div
          id={listboxId}
          role="listbox"
          aria-label={`${fieldPath} suggestions`}
          className="absolute left-0 right-0 z-40 mt-1.5 rounded-[var(--radius-card)] bg-[var(--surface-card)] border border-[var(--border-strong)] shadow-[var(--shadow-stuck)] overflow-hidden"
        >
          {/* Popover utility header */}
          <div className="px-3 py-2 border-b border-[var(--border-subtle)] bg-[var(--surface-subtle)]/60 flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-1.5 text-[11px] text-[var(--ink-muted)]">
              {config.defaultCapability ? (
                <button
                  type="button"
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => setShowAll((prev) => !prev)}
                  className={[
                    'px-2 py-0.5 rounded-full border text-[11px] font-medium transition-colors cursor-pointer',
                    showAll
                      ? 'border-[var(--border-strong)] bg-[var(--surface-card)] text-[var(--ink-primary)]'
                      : 'border-[var(--accent)]/40 bg-[var(--accent-soft)] text-[var(--accent-soft-ink)]',
                  ].join(' ')}
                >
                  {showAll
                    ? 'Showing all models'
                    : `${config.capabilityLabel ?? config.defaultCapability} · Show all`}
                </button>
              ) : (
                <span>
                  {loading
                    ? 'Searching…'
                    : hasSearchQuery
                      ? `${models.length >= 50 ? '50+' : models.length} result${models.length === 1 ? '' : 's'}`
                      : configuredProviderCount > 0
                        ? `${configuredProviderCount} provider${configuredProviderCount === 1 ? '' : 's'} · type to filter`
                        : 'Type to search catalog'}
                </span>
              )}

              {failedProviders.length > 0 ? (
                <span
                  title={errorTooltip}
                  className="inline-flex items-center gap-1 text-[var(--warn-ink)]"
                >
                  <AlertTriangle className="w-3 h-3" />
                  <span>
                    {failedProviders.length} provider error{failedProviders.length === 1 ? '' : 's'}
                  </span>
                </span>
              ) : null}
            </div>

            <Button
              type="button"
              variant="ghost"
              size="sm"
              disabled={refreshing}
              onMouseDown={(e) => e.preventDefault()}
              onClick={() => void handleRefresh()}
              icon={<RefreshCw className={`w-3 h-3 ${refreshing ? 'animate-spin' : ''}`} />}
              className="h-6 px-2 text-[11px]"
            >
              {refreshing ? 'Refreshing…' : 'Refresh'}
            </Button>
          </div>

          {fetchError ? (
            <div className="px-3 py-2 text-xs text-[var(--danger-ink)] bg-[var(--danger-soft)]/50 border-b border-[var(--border-subtle)]">
              {fetchError}
            </div>
          ) : null}

          <div className="max-h-72 overflow-y-auto divide-y divide-[var(--border-subtle)]/60">
            {/* Pinned sentinels */}
            {config.sentinels.length > 0 ? (
              <div className="py-1">
                <div className="px-3 py-1 text-[10px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
                  Special Values
                </div>
                {config.sentinels.map((sentinel, idx) => {
                  const isSelected = value === sentinel.value;
                  const isHighlighted = highlightedIdx === idx;
                  return (
                    <div
                      key={`sentinel:${sentinel.value}`}
                      id={`${listboxId}-opt-${idx}`}
                      role="option"
                      aria-selected={isSelected}
                      onMouseEnter={() => setHighlightedIdx(idx)}
                      onMouseDown={(e) => {
                        e.preventDefault();
                        selectValue(sentinel.value);
                      }}
                      className={[
                        'px-3 py-1.5 flex items-center justify-between gap-2 cursor-pointer transition-colors',
                        isHighlighted ? 'bg-[var(--accent-soft)]/60' : 'hover:bg-[var(--surface-subtle)]',
                      ].join(' ')}
                    >
                      <div className="min-w-0">
                        <span className="text-xs font-mono font-semibold text-[var(--ink-primary)]">
                          {sentinel.label}
                        </span>
                        <span className="ml-2 text-[11px] text-[var(--ink-muted)]">
                          {sentinel.description}
                        </span>
                      </div>
                      {isSelected ? <Check className="w-3.5 h-3.5 text-[var(--accent)] shrink-0" /> : null}
                    </div>
                  );
                })}
              </div>
            ) : null}

            {/* Provider-backed catalog entries */}
            <div className="py-1">
              {models.length === 0 ? (
                <div className="px-3 py-4 text-center text-xs text-[var(--ink-muted)]">
                  {loading
                    ? 'Loading catalog…'
                    : 'No matching catalog models. You can still save any custom model slug.'}
                </div>
              ) : (
                models.map((entry, idx) => {
                  const flatIdx = config.sentinels.length + idx;
                  const isSelected = value === entry.policy_value;
                  const isHighlighted = highlightedIdx === flatIdx;
                  const ctxLabel = formatContextLength(entry.context_length);
                  const priceLabel = formatPricePerMillion(
                    entry.prompt_price_per_million,
                    entry.completion_price_per_million,
                  );
                  const hasVision = Boolean(
                    entry.input_modalities?.includes('image') ||
                      entry.input_modalities?.includes('vision'),
                  );
                  const hasAudio = Boolean(entry.input_modalities?.includes('audio'));
                  const showDisplayName =
                    Boolean(entry.display_name) &&
                    entry.display_name !== entry.model_id &&
                    entry.display_name !== entry.policy_value;
                  const hasSpecPills = Boolean(hasVision || hasAudio || ctxLabel || priceLabel);

                  return (
                    <div
                      key={`${entry.provider}:${entry.policy_value}`}
                      id={`${listboxId}-opt-${flatIdx}`}
                      role="option"
                      aria-selected={isSelected}
                      onMouseEnter={() => setHighlightedIdx(flatIdx)}
                      onMouseDown={(e) => {
                        e.preventDefault();
                        selectValue(entry.policy_value);
                      }}
                      className={[
                        'px-3 py-2 cursor-pointer transition-colors',
                        isHighlighted ? 'bg-[var(--accent-soft)]/60' : 'hover:bg-[var(--surface-subtle)]',
                      ].join(' ')}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-xs font-mono font-semibold text-[var(--ink-primary)] truncate">
                          {entry.policy_value}
                        </span>
                        <div className="inline-flex items-center gap-1 shrink-0">
                          {entry.is_route_alias ? (
                            <OptionPill
                              tone="override"
                              title="Explicit envoy.llm.model-routes entry in application.yaml"
                            >
                              route
                            </OptionPill>
                          ) : null}
                          <OptionPill tone="neutral" mono>
                            {entry.provider}
                          </OptionPill>
                          {isSelected ? (
                            <Check className="w-3.5 h-3.5 text-[var(--accent)]" />
                          ) : null}
                        </div>
                      </div>

                      {showDisplayName ? (
                        <div className="mt-0.5 text-[11px] text-[var(--ink-muted)] truncate">
                          {entry.display_name}
                        </div>
                      ) : null}

                      {hasSpecPills ? (
                        <div className="mt-1.5 flex flex-wrap items-center gap-1">
                          {hasVision ? <OptionPill tone="ok">vision</OptionPill> : null}
                          {hasAudio ? <OptionPill tone="ok">audio</OptionPill> : null}
                          {ctxLabel ? (
                            <OptionPill tone="stat" mono title="Context window">
                              {ctxLabel}
                            </OptionPill>
                          ) : null}
                          {priceLabel ? (
                            <OptionPill
                              tone="stat"
                              mono
                              title="Prompt / completion USD per 1M tokens"
                            >
                              {priceLabel}
                            </OptionPill>
                          ) : null}
                        </div>
                      ) : null}
                    </div>
                  );
                })
              )}
            </div>
          </div>
        </div>
      ) : null}
    </div>
  );
}
