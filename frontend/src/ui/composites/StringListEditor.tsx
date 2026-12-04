import { useState } from 'react';
import { Plus, Trash2 } from 'lucide-react';
import { Button, Chip, TextArea, TextInput } from '../primitives';

export interface StringListEditorProps {
  items: string[];
  onChange: (next: string[]) => void;
  multiline?: boolean;
  mono?: boolean;
  placeholder?: string;
  addLabel?: string;
  disabled?: boolean;
  ariaLabel: string;
}

export function StringListEditor({
  items,
  onChange,
  multiline = false,
  mono = false,
  placeholder = 'Add item…',
  addLabel = 'Add',
  disabled = false,
  ariaLabel,
}: StringListEditorProps) {
  const [draft, setDraft] = useState('');

  const addItem = () => {
    const trimmed = draft.trim();
    if (!trimmed) return;
    onChange([...items, trimmed]);
    setDraft('');
  };

  if (!multiline) {
    return (
      <div className="space-y-2 w-full">
        {items.length > 0 ? (
          <div className="flex flex-wrap gap-1.5">
            {items.map((item, idx) => (
              <Chip
                key={`${idx}-${item}`}
                mono={mono}
                onRemove={disabled ? undefined : () => onChange(items.filter((_, i) => i !== idx))}
              >
                {item}
              </Chip>
            ))}
          </div>
        ) : (
          <div className="text-xs text-[var(--ink-muted)] italic">Empty list</div>
        )}
        <div className="flex items-center gap-2">
          <TextInput
            mono={mono}
            value={draft}
            disabled={disabled}
            placeholder={placeholder}
            aria-label={ariaLabel}
            onChange={(e) => setDraft(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') {
                e.preventDefault();
                addItem();
              }
            }}
            className="max-w-xs"
          />
          <Button
            variant="secondary"
            size="sm"
            disabled={disabled || !draft.trim()}
            onClick={addItem}
            icon={<Plus className="w-3.5 h-3.5" />}
          >
            {addLabel}
          </Button>
        </div>
      </div>
    );
  }

  return (
    <div className="space-y-2.5 w-full">
      {items.length === 0 ? (
        <div className="text-xs text-[var(--ink-muted)] italic">No entries configured</div>
      ) : (
        <div className="space-y-2">
          {items.map((item, idx) => (
            <div key={idx} className="flex items-start gap-2">
              <TextArea
                rows={2}
                mono={mono}
                value={item}
                disabled={disabled}
                aria-label={`${ariaLabel} entry ${idx + 1}`}
                onChange={(e) => {
                  const next = [...items];
                  next[idx] = e.target.value;
                  onChange(next);
                }}
              />
              <Button
                variant="ghost"
                size="sm"
                disabled={disabled}
                aria-label={`Remove entry ${idx + 1}`}
                onClick={() => onChange(items.filter((_, i) => i !== idx))}
                className="mt-1 shrink-0"
              >
                <Trash2 className="w-3.5 h-3.5" />
              </Button>
            </div>
          ))}
        </div>
      )}

      <div className="flex items-start gap-2">
        <TextArea
          rows={2}
          mono={mono}
          value={draft}
          disabled={disabled}
          placeholder={placeholder}
          aria-label={`New ${ariaLabel}`}
          onChange={(e) => setDraft(e.target.value)}
        />
        <Button
          variant="secondary"
          size="sm"
          disabled={disabled || !draft.trim()}
          onClick={addItem}
          icon={<Plus className="w-3.5 h-3.5" />}
          className="mt-1 shrink-0"
        >
          {addLabel}
        </Button>
      </div>
    </div>
  );
}
