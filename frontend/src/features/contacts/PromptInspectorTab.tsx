import { useCallback, useEffect, useMemo, useState, type CSSProperties } from 'react';
import { Check, Copy, Eye, EyeOff, FileAudio, Image as ImageIcon, RefreshCw, Wrench } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { formatBytesHelper, formatShortTimestamp } from '../../api/policySections';
import { useRefreshSpin } from '../../hooks/useRefreshSpin';
import type {
  ContactPromptResponse,
  PromptHistoryBlock,
  PromptOriginSource,
  PromptSanitizedPart,
  PromptTextBlock,
} from '../../api/types';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  EmptyState,
  SegmentedTabs,
  SubtlePanel,
} from '../../ui/primitives';
import { resolveActionBadgeTone, resolveExecutedActions } from '../live/liveFormatters';

const ORIGIN_COLOR_VARS = [
  'var(--origin-c0)',
  'var(--origin-c1)',
  'var(--origin-c2)',
  'var(--origin-c3)',
  'var(--origin-c4)',
  'var(--origin-c5)',
  'var(--origin-c6)',
  'var(--origin-c7)',
  'var(--origin-c8)',
  'var(--origin-c9)',
] as const;

interface OriginTraceContext {
  sourceById: Map<string, PromptOriginSource>;
  colorById: Map<string, string>;
  activeSourceId: string | null;
  pinnedSourceId: string | null;
  onEnter: (sourceId: string) => void;
  onLeave: (sourceId: string) => void;
  onTogglePin: (sourceId: string) => void;
}

function originColorStyle(color: string | undefined): CSSProperties | undefined {
  if (!color) return undefined;
  return { '--origin-color': color } as CSSProperties;
}

function formatBlock3Plaintext(block3: PromptHistoryBlock): string {
  return block3.messages
    .map((msg, idx) => {
      const lines = [`[${idx + 1}] ${msg.role.toUpperCase()}`];
      if (msg.reasoning_content) {
        lines.push(`<reasoning>\n${msg.reasoning_content}\n</reasoning>`);
      }
      for (const part of msg.parts) {
        if (part.type === 'text') {
          lines.push(part.text ?? '');
        } else if (part.type === 'image' || part.type === 'audio') {
          const size = formatBytesHelper(part.approx_bytes);
          lines.push(`[${part.type}: ${part.mime_type ?? 'unknown'}${size ? ` · ${size}` : ''}]`);
        } else if (part.type === 'tool_use') {
          lines.push(`tool_use ${part.tool_name ?? ''}(${part.arguments_json ?? '{}'})`);
        } else if (part.type === 'tool_result') {
          lines.push(
            `tool_result ${part.tool_name ?? ''}${part.is_error ? ' [ERROR]' : ''}: ${part.text ?? ''}`,
          );
        }
      }
      return lines.join('\n');
    })
    .join('\n\n');
}

function CopyButton({ text, label }: { text: string; label: string }) {
  const [copied, setCopied] = useState(false);

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(text);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1800);
    } catch {
      // Clipboard unavailable in restricted browser context.
    }
  };

  return (
    <Button
      variant="ghost"
      size="sm"
      icon={copied ? <Check className="w-3.5 h-3.5" /> : <Copy className="w-3.5 h-3.5" />}
      onClick={handleCopy}
      aria-label={label}
    >
      {copied ? 'Copied' : 'Copy'}
    </Button>
  );
}

function TextBlockCard({
  blockNumber,
  title,
  description,
  block,
  originTrace,
}: {
  blockNumber: number;
  title: string;
  description: string;
  block: PromptTextBlock;
  originTrace?: OriginTraceContext;
}) {
  const spans = block.spans && block.spans.length > 0 ? block.spans : null;

  return (
    <Card>
      <CardHeader
        title={
          <span className="flex flex-wrap items-center gap-2">
            <span>
              Block {blockNumber} · {title}
            </span>
            <Badge tone={block.cached ? 'ok' : 'warn'}>{block.cached ? 'Cached' : 'Uncached'}</Badge>
            <Badge tone="neutral" mono>
              ~{block.estimated_tokens.toLocaleString()} tok
            </Badge>
          </span>
        }
        description={description}
        actions={<CopyButton text={block.text} label={`Copy Block ${blockNumber}`} />}
      />
      <CardBody>
        {block.text.trim().length === 0 ? (
          <div className="text-xs italic text-[var(--ink-muted)]">(Empty)</div>
        ) : spans && originTrace ? (
          <div className="p-3.5 rounded-[var(--radius-ctrl)] bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-xs font-mono text-[var(--ink-primary)] leading-relaxed space-y-1">
            {spans.map((span, idx) => {
              const sourceId = span.source_id ?? null;
              const source = sourceId ? originTrace.sourceById.get(sourceId) : undefined;
              if (!sourceId || !source) {
                return (
                  <div
                    key={idx}
                    className="px-1.5 pt-2 text-[var(--ink-muted)] font-semibold whitespace-pre-wrap break-words"
                  >
                    {span.text}
                  </div>
                );
              }
              const isActive = originTrace.activeSourceId === sourceId;
              const isPinned = originTrace.pinnedSourceId === sourceId;
              return (
                <div
                  key={idx}
                  tabIndex={0}
                  data-origin-source={sourceId}
                  data-active={isActive ? 'true' : 'false'}
                  data-pinned={isPinned ? 'true' : 'false'}
                  style={originColorStyle(originTrace.colorById.get(sourceId))}
                  className="envoy-origin-span"
                  onMouseEnter={() => originTrace.onEnter(sourceId)}
                  onMouseLeave={() => originTrace.onLeave(sourceId)}
                  onFocus={() => originTrace.onEnter(sourceId)}
                  onBlur={() => originTrace.onLeave(sourceId)}
                  onClick={() => originTrace.onTogglePin(sourceId)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault();
                      originTrace.onTogglePin(sourceId);
                    }
                  }}
                >
                  <span className="envoy-origin-rider">{source.label}</span>
                  <div className="whitespace-pre-wrap break-words">{span.text}</div>
                </div>
              );
            })}
          </div>
        ) : (
          <pre className="p-3 rounded-[var(--radius-ctrl)] bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-xs font-mono text-[var(--ink-primary)] whitespace-pre-wrap break-words leading-relaxed">
            {block.text}
          </pre>
        )}
      </CardBody>
    </Card>
  );
}

function SanitizedPartView({ part }: { part: PromptSanitizedPart }) {
  if (part.type === 'text') {
    return (
      <pre className="text-xs font-mono text-[var(--ink-primary)] whitespace-pre-wrap break-words leading-relaxed">
        {part.text ?? ''}
      </pre>
    );
  }
  if (part.type === 'image' || part.type === 'audio') {
    const size = formatBytesHelper(part.approx_bytes);
    return (
      <div className="inline-flex items-center gap-1.5 px-2.5 py-1 rounded-[var(--radius-ctrl)] bg-[var(--surface-card)] border border-[var(--border-subtle)] text-xs text-[var(--ink-secondary)]">
        {part.type === 'image' ? (
          <ImageIcon className="w-3.5 h-3.5 text-[var(--ink-muted)]" />
        ) : (
          <FileAudio className="w-3.5 h-3.5 text-[var(--ink-muted)]" />
        )}
        <span className="font-mono">
          {part.mime_type ?? part.type}
          {size ? ` · ${size}` : ''}
        </span>
        <span className="text-[11px] text-[var(--ink-muted)]">(binary omitted)</span>
      </div>
    );
  }
  if (part.type === 'tool_use') {
    return (
      <div className="space-y-1">
        <div className="flex items-center gap-1.5 text-xs">
          <Wrench className="w-3.5 h-3.5 text-[var(--ink-muted)]" />
          <Badge tone="accent" mono>
            {part.tool_name}
          </Badge>
          {part.tool_use_id ? (
            <span className="text-[11px] font-mono text-[var(--ink-muted)]">{part.tool_use_id}</span>
          ) : null}
        </div>
        <pre className="p-2 rounded-[var(--radius-ctrl)] bg-[var(--surface-card)] border border-[var(--border-subtle)] text-[11px] font-mono text-[var(--ink-secondary)] whitespace-pre-wrap break-words">
          {part.arguments_json ?? '{}'}
        </pre>
      </div>
    );
  }
  return (
    <div className="space-y-1">
      <div className="flex items-center gap-1.5 text-xs">
        <Badge tone={part.is_error ? 'danger' : 'neutral'} mono>
          result: {part.tool_name}
        </Badge>
        {part.is_error ? <Badge tone="danger">error</Badge> : null}
      </div>
      <pre className="p-2 rounded-[var(--radius-ctrl)] bg-[var(--surface-card)] border border-[var(--border-subtle)] text-[11px] font-mono text-[var(--ink-secondary)] whitespace-pre-wrap break-words">
        {part.text ?? ''}
      </pre>
    </div>
  );
}

export function PromptInspectorTab({ chatId }: { chatId: number }) {
  const [data, setData] = useState<ContactPromptResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const { spinKey, triggerSpin } = useRefreshSpin();
  const [error, setError] = useState<string | null>(null);
  // ADR 0007 §7: Mask Block 3 raw chat excerpt inline behind a click-to-reveal placeholder.
  const [block3Revealed, setBlock3Revealed] = useState(false);
  // ADR 0007 §7: Hover-only vs. Always-show origin-trace bubbles with cross-block highlighting.
  const [originDisplayMode, setOriginDisplayMode] = useState<'hover' | 'always'>('hover');
  const [hoveredSourceId, setHoveredSourceId] = useState<string | null>(null);
  const [pinnedSourceId, setPinnedSourceId] = useState<string | null>(null);

  const loadPrompt = useCallback(
    async (isRefresh = false) => {
      if (isRefresh) {
        setRefreshing(true);
      } else {
        setLoading(true);
      }
      setError(null);
      try {
        const res = await adminApi.getContactPrompt(chatId);
        setData(res);
      } catch (err) {
        setError(err instanceof AdminApiError ? err.message : 'Failed to load prompt snapshot');
      } finally {
        setLoading(false);
        setRefreshing(false);
      }
    },
    [chatId],
  );

  useEffect(() => {
    setBlock3Revealed(false);
    setHoveredSourceId(null);
    setPinnedSourceId(null);
    void loadPrompt(false);
  }, [loadPrompt]);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setPinnedSourceId(null);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, []);

  const snap = data?.available ? data.snapshot ?? null : null;

  const originTrace = useMemo<OriginTraceContext>(() => {
    const sourceById = new Map<string, PromptOriginSource>();
    const colorById = new Map<string, string>();
    const sources = snap?.sources ?? [];
    sources.forEach((src, idx) => {
      sourceById.set(src.source_id, src);
      colorById.set(src.source_id, ORIGIN_COLOR_VARS[idx % ORIGIN_COLOR_VARS.length]);
    });
    const activeSourceId = hoveredSourceId ?? pinnedSourceId;
    return {
      sourceById,
      colorById,
      activeSourceId,
      pinnedSourceId,
      onEnter: (id) => setHoveredSourceId(id),
      onLeave: (id) => setHoveredSourceId((prev) => (prev === id ? null : prev)),
      onTogglePin: (id) => setPinnedSourceId((prev) => (prev === id ? null : id)),
    };
  }, [snap?.sources, hoveredSourceId, pinnedSourceId]);

  if (loading) {
    return (
      <div className="py-12 text-center text-xs text-[var(--ink-muted)]">
        Loading last assembled prompt…
      </div>
    );
  }

  if (error) {
    return (
      <Banner
        tone="danger"
        action={
          <Button variant="secondary" size="sm" onClick={() => void loadPrompt(true)}>
            Retry
          </Button>
        }
      >
        {error}
      </Banner>
    );
  }

  if (!snap) {
    return (
      <EmptyState
        title="No prompt snapshot captured yet"
        description="Envoy retains the last live-assembled 4-block prompt in memory once a turn runs for this contact (cleared on restart; viewing this tab never triggers prompt assembly)."
        action={
          <Button
            variant="secondary"
            size="sm"
            disabled={refreshing}
            icon={
              <RefreshCw
                key={spinKey}
                className={`w-3.5 h-3.5 ${refreshing ? 'animate-spin' : spinKey > 0 ? 'envoy-spin-once' : ''}`}
              />
            }
            onClick={() => {
              triggerSpin();
              void loadPrompt(true);
            }}
          >
            Refresh
          </Button>
        }
      />
    );
  }

  const totalPromptTokens =
    snap.usage.input_tokens +
    snap.usage.cache_creation_input_tokens +
    snap.usage.cache_read_input_tokens;
  const cacheHitPct =
    totalPromptTokens > 0
      ? Math.round((snap.usage.cache_read_input_tokens / totalPromptTokens) * 100)
      : null;

  const hasOrigins = (snap.sources?.length ?? 0) > 0;
  const fieldOrigins = snap.field_origins ?? {};
  const headerPills: { key: string; label: string; value: string; fieldPath: string }[] = [
    { key: 'model', label: 'model', value: snap.model, fieldPath: 'model' },
    { key: 'mode', label: 'mode', value: snap.mode, fieldPath: 'mode' },
    { key: 'reasoning', label: 'reasoning', value: snap.reasoning_effort, fieldPath: 'reasoning_effort' },
    { key: 'cache', label: 'cache_ttl', value: snap.cache_ttl, fieldPath: 'cache_ttl' },
    {
      key: 'toolpack',
      label: 'tools',
      value: `${snap.tool_names.length} exposed`,
      fieldPath: 'toolpack',
    },
  ];

  return (
    <div
      className="space-y-4"
      data-origin-show-all={originDisplayMode === 'always' ? 'true' : 'false'}
      data-origin-has-active={originTrace.activeSourceId ? 'true' : 'false'}
    >
      {/* Metadata & Usage Summary */}
      <Card>
        <CardHeader
          title="Last Live-Assembled Prompt Snapshot"
          description="Read-only in-memory capture of the final LLM round from the most recent turn (never persisted to SQLite)."
          actions={
            <div className="flex flex-wrap items-center gap-2">
              {hasOrigins ? (
                <SegmentedTabs
                  options={[
                    { id: 'hover', label: 'Hover origins' },
                    { id: 'always', label: 'Always show' },
                  ]}
                  value={originDisplayMode}
                  onChange={(v) => setOriginDisplayMode(v as 'hover' | 'always')}
                  ariaLabel="Origin trace display mode"
                />
              ) : null}
              <Button
                variant="secondary"
                size="sm"
                disabled={refreshing}
                icon={
                  <RefreshCw
                    key={spinKey}
                    className={`w-3.5 h-3.5 ${refreshing ? 'animate-spin' : spinKey > 0 ? 'envoy-spin-once' : ''}`}
                  />
                }
                onClick={() => {
                  triggerSpin();
                  void loadPrompt(true);
                }}
              >
                Refresh
              </Button>
            </div>
          }
        />
        <CardBody className="space-y-3">
          {/* Option A header pills with floating centered top-edge riders (zero width shift) */}
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="envoy-origin-pill-row">
              {headerPills.map((pill) => {
                const sourceId = fieldOrigins[pill.fieldPath];
                const source = sourceId ? originTrace.sourceById.get(sourceId) : undefined;
                const isActive = Boolean(sourceId && originTrace.activeSourceId === sourceId);
                const isPinned = Boolean(sourceId && originTrace.pinnedSourceId === sourceId);
                if (!sourceId || !source) {
                  return (
                    <Badge key={pill.key} tone="neutral" mono>
                      {pill.label}: {pill.value}
                    </Badge>
                  );
                }
                return (
                  <button
                    key={pill.key}
                    type="button"
                    data-origin-source={sourceId}
                    data-active={isActive ? 'true' : 'false'}
                    data-pinned={isPinned ? 'true' : 'false'}
                    style={originColorStyle(originTrace.colorById.get(sourceId))}
                    className="envoy-origin-pill"
                    onMouseEnter={() => originTrace.onEnter(sourceId)}
                    onMouseLeave={() => originTrace.onLeave(sourceId)}
                    onFocus={() => originTrace.onEnter(sourceId)}
                    onBlur={() => originTrace.onLeave(sourceId)}
                    onClick={() => originTrace.onTogglePin(sourceId)}
                  >
                    <span className="envoy-origin-pill-rider">{source.label}</span>
                    <span className="text-[var(--ink-muted)]">{pill.label}:</span>
                    <span className="font-mono font-medium text-[var(--ink-primary)]">
                      {pill.value}
                    </span>
                  </button>
                );
              })}
              {resolveExecutedActions(snap).map((action, idx) => (
                <Badge key={`${action}-${idx}`} tone={resolveActionBadgeTone(action)} mono>
                  {action}
                </Badge>
              ))}
              <Badge tone="neutral" mono>
                {snap.tool_rounds} round{snap.tool_rounds === 1 ? '' : 's'}
              </Badge>
            </div>

            <span className="text-[11px] text-[var(--ink-muted)] font-mono">
              Captured {formatShortTimestamp(snap.assembled_at)}
              {snap.session_key ? ` · ${snap.session_key}` : ''}
            </span>
          </div>

          <SubtlePanel className="p-3 flex flex-wrap items-center gap-x-5 gap-y-2 text-xs">
            <div>
              <span className="text-[var(--ink-muted)]">Estimated blocks: </span>
              <span className="font-mono font-semibold">
                ~{snap.total_estimated_tokens.toLocaleString()} tok
              </span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Cache read: </span>
              <span className="font-mono font-semibold">
                {snap.usage.cache_read_input_tokens.toLocaleString()}
              </span>
              {cacheHitPct !== null ? (
                <span className="text-[var(--ink-muted)]"> ({cacheHitPct}%)</span>
              ) : null}
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Cache write: </span>
              <span className="font-mono">
                {snap.usage.cache_creation_input_tokens.toLocaleString()}
              </span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Uncached in: </span>
              <span className="font-mono">{snap.usage.input_tokens.toLocaleString()}</span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Out: </span>
              <span className="font-mono">{snap.usage.output_tokens.toLocaleString()}</span>
            </div>
            {snap.usage.reasoning_tokens > 0 ? (
              <div>
                <span className="text-[var(--ink-muted)]">Reasoning: </span>
                <span className="font-mono">{snap.usage.reasoning_tokens.toLocaleString()}</span>
              </div>
            ) : null}
            {typeof snap.usage.cost_usd === 'number' ? (
              <div>
                <span className="text-[var(--ink-muted)]">Cost: </span>
                <span className="font-mono">${snap.usage.cost_usd.toFixed(4)}</span>
              </div>
            ) : null}
          </SubtlePanel>

          <div className="flex flex-wrap items-center gap-1.5">
            <span className="text-[11px] font-medium text-[var(--ink-muted)] mr-1">
              Exposed tools ({snap.tool_names.length}):
            </span>
            {snap.tool_names.length === 0 ? (
              <span className="text-xs italic text-[var(--ink-muted)]">None</span>
            ) : (
              snap.tool_names.map((name) => (
                <Badge key={name} tone="neutral" mono>
                  {name}
                </Badge>
              ))
            )}
          </div>
        </CardBody>
      </Card>

      {/* Block 1 */}
      <TextBlockCard
        blockNumber={1}
        title="Global Static Prefix"
        description="Runtime rules (dm-runtime-rules.md) plus optional owner profile shared across all chats."
        block={snap.block1}
        originTrace={hasOrigins ? originTrace : undefined}
      />

      {/* Block 2 */}
      <TextBlockCard
        blockNumber={2}
        title="Session-Pinned Contact Context"
        description="Frozen on session wake-up: chat metadata, StyleProfile, Tier 2 Honcho memory snapshot, instructions, and active directives."
        block={snap.block2}
        originTrace={hasOrigins ? originTrace : undefined}
      />

      {/* Block 3 — Uniform Card with Inline Click-to-Reveal Mask */}
      <Card>
        <CardHeader
          title={
            <span className="flex flex-wrap items-center gap-2">
              <span>Block 3 · Append-Only Conversation History</span>
              <Badge tone={snap.block3.cached ? 'ok' : 'warn'}>
                {snap.block3.cached ? 'Cached' : 'Uncached'}
              </Badge>
              <Badge tone="neutral" mono>
                ~{snap.block3.estimated_tokens.toLocaleString()} tok
              </Badge>
              <Badge tone="neutral" mono>
                {snap.block3.message_count} chunk{snap.block3.message_count === 1 ? '' : 's'}
              </Badge>
              {snap.block3.has_binary_media_placeholders ? (
                <Badge tone="neutral">media stripped</Badge>
              ) : null}
            </span>
          }
          description="Chronological Tier 1 history and in-turn tool calls/results sent to the LLM."
          actions={
            block3Revealed ? (
              <div className="flex items-center gap-1.5">
                <Button
                  variant="ghost"
                  size="sm"
                  icon={<EyeOff className="w-3.5 h-3.5" />}
                  onClick={() => setBlock3Revealed(false)}
                >
                  Hide
                </Button>
                <CopyButton text={formatBlock3Plaintext(snap.block3)} label="Copy Block 3" />
              </div>
            ) : null
          }
        />
        <CardBody>
          {!block3Revealed ? (
            <button
              type="button"
              onClick={() => setBlock3Revealed(true)}
              className="w-full p-5 rounded-[var(--radius-ctrl)] bg-[var(--surface-subtle)] border border-dashed border-[var(--border-strong)] hover:border-[var(--accent)] hover:bg-[var(--accent-soft)]/30 transition-colors flex flex-col items-center justify-center gap-1.5 text-center cursor-pointer"
            >
              <span className="inline-flex items-center gap-2 text-xs font-medium text-[var(--ink-primary)]">
                <Eye className="w-4 h-4 text-[var(--accent)]" />
                <span>Recent chat excerpt — click to reveal</span>
              </span>
              <span className="text-[11px] text-[var(--ink-muted)] font-mono">
                {snap.block3.message_count} message chunk{snap.block3.message_count === 1 ? '' : 's'} · ~
                {snap.block3.estimated_tokens.toLocaleString()} tokens
              </span>
            </button>
          ) : snap.block3.messages.length === 0 ? (
            <div className="text-xs italic text-[var(--ink-muted)]">(No Block 3 history messages)</div>
          ) : (
            <div className="space-y-2.5">
              {snap.block3.messages.map((msg, idx) => (
                <div
                  key={idx}
                  className="p-3 rounded-[var(--radius-ctrl)] bg-[var(--surface-subtle)] border border-[var(--border-subtle)] space-y-2"
                >
                  <div className="flex items-center justify-between gap-2">
                    <Badge
                      tone={
                        msg.role === 'user'
                          ? 'accent'
                          : msg.role === 'assistant'
                            ? 'ok'
                            : 'neutral'
                      }
                      mono
                    >
                      {msg.role}
                    </Badge>
                    <span className="text-[11px] font-mono text-[var(--ink-muted)]">#{idx + 1}</span>
                  </div>
                  {msg.reasoning_content ? (
                    <div className="p-2 rounded-[var(--radius-ctrl)] bg-[var(--surface-card)] border border-[var(--border-subtle)] text-[11px] font-mono text-[var(--ink-muted)] whitespace-pre-wrap break-words">
                      <div className="text-[10px] uppercase tracking-wider mb-1 font-sans font-semibold">
                        Reasoning
                      </div>
                      {msg.reasoning_content}
                    </div>
                  ) : null}
                  <div className="space-y-2">
                    {msg.parts.map((part, pIdx) => (
                      <SanitizedPartView key={pIdx} part={part} />
                    ))}
                  </div>
                </div>
              ))}
            </div>
          )}
        </CardBody>
      </Card>

      {/* Block 4 */}
      <TextBlockCard
        blockNumber={4}
        title="Volatile Turn Suffix"
        description="Always-uncached per-turn state: local clock, unread count, active outbound jobs, burst messages, and media gate notices."
        block={snap.block4}
      />
    </div>
  );
}
