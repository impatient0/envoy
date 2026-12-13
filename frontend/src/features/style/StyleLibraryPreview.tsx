import { useState } from 'react';
import { CornerDownRight } from 'lucide-react';
import { formatShortTimestamp } from '../../api/policySections';
import type {
  CuratedStyleExcerpt,
  StyleCandidateMessage,
  StyleLibraryDetail,
  StyleMetrics,
} from '../../api/types';
import { Badge, Card, CardBody, CardHeader, EmptyState, SubtlePanel, type BadgeTone } from '../../ui/primitives';

function slotBadgeTone(slot: string): BadgeTone {
  switch (slot) {
    case 'quote_reply':
      return 'accent';
    case 'multi_bubble_reply':
      return 'ok';
    case 'owner_opener':
      return 'override';
    case 'reaction':
      return 'accent';
    default:
      return 'neutral';
  }
}

function formatPct(frac: number | null | undefined): string {
  if (typeof frac !== 'number' || !Number.isFinite(frac)) return '—';
  return `${Math.round(frac * 100)}%`;
}

function StickerThumb({ stickerId, fallbackEmoji }: { stickerId: string; fallbackEmoji?: string | null }) {
  const [failed, setFailed] = useState(false);
  const src = `/admin/api/stickers/${encodeURIComponent(stickerId)}/thumbnail`;

  if (failed) {
    return (
      <div className="w-10 h-10 rounded-lg bg-[var(--surface-subtle)] border border-[var(--border-subtle)] flex items-center justify-center text-lg shrink-0">
        {fallbackEmoji || '🏷️'}
      </div>
    );
  }
  return (
    <img
      src={src}
      alt={fallbackEmoji ? `Sticker ${fallbackEmoji}` : `Sticker ${stickerId}`}
      width={40}
      height={40}
      onError={() => setFailed(true)}
      className="w-10 h-10 rounded-lg object-contain bg-[var(--surface-subtle)] border border-[var(--border-subtle)] shrink-0"
    />
  );
}

function MetricsStrip({ metrics }: { metrics: StyleMetrics }) {
  const items = [
    { label: 'Mean bubbles', value: metrics.mean_bubbles.toFixed(1) },
    { label: 'Median chars', value: String(Math.round(metrics.median_bubble_chars)) },
    { label: 'Lowercase', value: formatPct(metrics.lowercase_frac) },
    { label: 'Trailing period', value: formatPct(metrics.trailing_period_frac) },
    { label: 'Emoji rate', value: formatPct(metrics.emoji_rate) },
    { label: 'Reaction rate', value: formatPct(metrics.reaction_rate) },
    { label: 'Sticker share', value: formatPct(metrics.sticker_share) },
  ];
  return (
    <div className="grid grid-cols-2 sm:grid-cols-4 lg:grid-cols-7 gap-2">
      {items.map((item) => (
        <div
          key={item.label}
          className="px-2.5 py-2 rounded-[var(--radius-control)] bg-[var(--surface-subtle)] border border-[var(--border-subtle)]"
        >
          <div className="text-[10px] uppercase tracking-wide text-[var(--ink-muted)]">{item.label}</div>
          <div className="text-sm font-mono font-semibold text-[var(--ink-primary)] mt-0.5">
            {item.value}
          </div>
        </div>
      ))}
    </div>
  );
}

function ExcerptRow({ excerpt }: { excerpt: CuratedStyleExcerpt }) {
  const renderBubble = (msg: StyleCandidateMessage) => {
    const isOwner = msg.role === 'owner';
    return (
      <div
        key={`${excerpt.snippet_id}-${msg.msg_id}`}
        className={`px-3 py-2 rounded-[var(--radius-control)] border text-xs ${
          isOwner
            ? 'bg-[var(--accent-soft)]/50 border-[var(--accent-border)]'
            : 'bg-[var(--surface-subtle)] border-[var(--border-subtle)]'
        }`}
      >
        <div className="flex flex-wrap items-center gap-1.5 mb-1">
          <Badge tone={isOwner ? 'accent' : 'neutral'} mono>
            {isOwner ? 'owner' : 'peer'} #{msg.msg_id}
          </Badge>
          {msg.reply_to_msg_id ? (
            <span className="inline-flex items-center gap-1 text-[10px] font-mono text-[var(--ink-muted)]">
              <CornerDownRight className="w-3 h-3" />
              reply to #{msg.reply_to_msg_id}
            </span>
          ) : null}
          {msg.media_type ? (
            <Badge tone="neutral" mono>
              {msg.media_type}
              {msg.sticker_emoji ? ` ${msg.sticker_emoji}` : ''}
            </Badge>
          ) : null}
        </div>
        {msg.text ? (
          <div className="whitespace-pre-wrap break-words text-[var(--ink-primary)] leading-relaxed">
            {msg.text}
          </div>
        ) : (
          <div className="italic text-[var(--ink-muted)]">(media or reaction only)</div>
        )}
        {msg.reactions && msg.reactions.length > 0 ? (
          <div className="flex flex-wrap gap-1 mt-1.5">
            {msg.reactions.map((r, idx) => (
              <Badge key={`${r.emoji}-${idx}`} tone={r.chosen ? 'accent' : 'neutral'} mono>
                {r.emoji} ×{r.count}
                {r.chosen ? ' (owner)' : ''}
              </Badge>
            ))}
          </div>
        ) : null}
      </div>
    );
  };

  return (
    <SubtlePanel className="p-3 space-y-2">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <Badge tone={slotBadgeTone(excerpt.slot)} mono>
            {excerpt.slot}
          </Badge>
          <span className="text-[11px] font-mono text-[var(--ink-muted)]">{excerpt.snippet_id}</span>
        </div>
        {excerpt.why ? (
          <span className="text-[11px] text-[var(--ink-muted)] italic truncate max-w-[420px]">
            {excerpt.why}
          </span>
        ) : null}
      </div>
      <div className="space-y-1.5">{excerpt.messages.map(renderBubble)}</div>
    </SubtlePanel>
  );
}

export interface StyleLibraryPreviewProps {
  profile: StyleLibraryDetail;
  headerActions?: React.ReactNode;
}

export function StyleLibraryPreview({ profile, headerActions }: StyleLibraryPreviewProps) {
  const notes = profile.curated?.pragmatic_notes ?? [];
  const excerpts = profile.curated?.excerpts ?? [];
  const emojis = profile.pragmatics?.emojis ?? [];
  const reactions = profile.pragmatics?.reactions ?? [];
  const stickers = profile.pragmatics?.stickers ?? [];
  const hasPragmatics = emojis.length > 0 || reactions.length > 0 || stickers.length > 0;

  return (
    <div className="space-y-4">
      <Card>
        <CardHeader
          title={
            <span className="inline-flex flex-wrap items-center gap-2">
              <span>{profile.name}</span>
              <Badge tone="accent" mono>
                library:{profile.slug}
              </Badge>
              {profile.referencing_scopes.length > 0 ? (
                <Badge tone="neutral">
                  Used by {profile.referencing_scopes.length}{' '}
                  {profile.referencing_scopes.length === 1 ? 'scope' : 'scopes'}
                </Badge>
              ) : null}
            </span>
          }
          description={
            profile.description?.trim() ||
            'Reusable reference voice template injected into Block 2 with anti-bleed framing.'
          }
          actions={headerActions}
        />
        <CardBody className="space-y-4">
          <div className="flex flex-wrap items-center gap-3 text-[11px] text-[var(--ink-muted)]">
            <span>Updated {formatShortTimestamp(profile.updated_at)}</span>
            {profile.curated_model ? (
              <span>
                Extracted with <code className="font-mono">{profile.curated_model}</code>
              </span>
            ) : (
              <span>Hand-authored or imported template</span>
            )}
            <span>
              {notes.length} {notes.length === 1 ? 'note' : 'notes'} · {excerpts.length}{' '}
              {excerpts.length === 1 ? 'excerpt' : 'excerpts'}
            </span>
          </div>

          {profile.metrics ? <MetricsStrip metrics={profile.metrics} /> : null}

          <div className="space-y-2">
            <div className="text-xs font-semibold text-[var(--ink-primary)]">Pragmatic Voice Notes</div>
            {notes.length === 0 ? (
              <div className="text-xs text-[var(--ink-muted)] italic">
                No pragmatic voice notes configured in this template.
              </div>
            ) : (
              <ul className="space-y-1.5 list-disc pl-4 text-xs text-[var(--ink-primary)] leading-relaxed">
                {notes.map((note, idx) => (
                  <li key={idx}>{note}</li>
                ))}
              </ul>
            )}
          </div>
        </CardBody>
      </Card>

      <Card>
        <CardHeader
          title="Reference Style Excerpts"
          description="Sanitized example exchanges demonstrating tone, punctuation, and bubble cadence."
          actions={<Badge tone="neutral">{excerpts.length}</Badge>}
        />
        <CardBody>
          {excerpts.length === 0 ? (
            <EmptyState
              title="Notes-only template"
              description="This library profile does not include few-shot excerpts; Block 2 will rely on its pragmatic notes and metrics."
            />
          ) : (
            <div className="space-y-3">
              {excerpts.map((excerpt) => (
                <ExcerptRow key={excerpt.snippet_id} excerpt={excerpt} />
              ))}
            </div>
          )}
        </CardBody>
      </Card>

      {hasPragmatics ? (
        <Card>
          <CardHeader
            title="Template Sticker, Emoji & Reaction Pragmatics"
            description="Toolpack-gated at runtime; disabled items are omitted from Block 2."
          />
          <CardBody className="space-y-4">
            {emojis.length > 0 ? (
              <div className="space-y-2">
                <div className="text-xs font-semibold text-[var(--ink-primary)]">
                  Inline Emojis ({emojis.filter((e) => !e.disabled).length}/{emojis.length} enabled)
                </div>
                <div className="space-y-1.5">
                  {emojis.map((entry) => (
                    <div
                      key={entry.emoji}
                      className={`flex flex-wrap items-center gap-2 px-3 py-2 rounded-[var(--radius-control)] border border-[var(--border-subtle)] text-xs ${
                        entry.disabled ? 'opacity-55 bg-[var(--surface-subtle)]' : ''
                      }`}
                    >
                      <span className="text-base leading-none">{entry.emoji}</span>
                      <Badge tone="neutral" mono>
                        ×{entry.owner_send_count}
                      </Badge>
                      <span className="text-[var(--ink-primary)] flex-1 min-w-[160px]">
                        {entry.meaning_and_register}
                      </span>
                      {entry.disabled ? <Badge tone="neutral">disabled</Badge> : null}
                    </div>
                  ))}
                </div>
              </div>
            ) : null}

            {reactions.length > 0 ? (
              <div className="space-y-2">
                <div className="text-xs font-semibold text-[var(--ink-primary)]">
                  Reactions ({reactions.filter((r) => !r.disabled).length}/{reactions.length} enabled)
                </div>
                <div className="space-y-1.5">
                  {reactions.map((entry) => (
                    <div
                      key={entry.emoji}
                      className={`flex flex-wrap items-center gap-2 px-3 py-2 rounded-[var(--radius-control)] border border-[var(--border-subtle)] text-xs ${
                        entry.disabled ? 'opacity-55 bg-[var(--surface-subtle)]' : ''
                      }`}
                    >
                      <span className="text-base leading-none">{entry.emoji}</span>
                      <Badge tone="neutral" mono>
                        ×{entry.owner_reaction_count}
                      </Badge>
                      <span className="text-[var(--ink-primary)] flex-1 min-w-[160px]">
                        {entry.when_to_use}
                      </span>
                      {entry.disabled ? <Badge tone="neutral">disabled</Badge> : null}
                    </div>
                  ))}
                </div>
              </div>
            ) : null}

            {stickers.length > 0 ? (
              <div className="space-y-2">
                <div className="text-xs font-semibold text-[var(--ink-primary)]">
                  Stickers ({stickers.filter((s) => !s.disabled).length}/{stickers.length} enabled)
                </div>
                <div className="space-y-1.5">
                  {stickers.map((entry) => (
                    <div
                      key={entry.sticker_id}
                      className={`flex items-center gap-3 px-3 py-2 rounded-[var(--radius-control)] border border-[var(--border-subtle)] text-xs ${
                        entry.disabled ? 'opacity-55 bg-[var(--surface-subtle)]' : ''
                      }`}
                    >
                      <StickerThumb
                        stickerId={entry.sticker_id}
                        fallbackEmoji={entry.sticker_emoji}
                      />
                      <div className="min-w-0 flex-1 space-y-0.5">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="font-mono text-[11px] text-[var(--ink-secondary)]">
                            {entry.sticker_id}
                          </span>
                          {entry.tone ? <Badge tone="accent">{entry.tone}</Badge> : null}
                          {entry.disabled ? <Badge tone="neutral">disabled</Badge> : null}
                        </div>
                        <div className="text-[var(--ink-primary)]">
                          {entry.when_to_use || entry.visual_summary || 'No usage trigger'}
                        </div>
                      </div>
                    </div>
                  ))}
                </div>
              </div>
            ) : null}
          </CardBody>
        </Card>
      ) : null}
    </div>
  );
}
