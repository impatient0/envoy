export interface CheckboxProps {
  checked: boolean;
  onChange: (next: boolean) => void;
  disabled?: boolean;
  ariaLabel?: string;
  id?: string;
  className?: string;
}

/**
 * Custom C2 squircle checkbox primitive with recessed unchecked well
 * (75% --surface-subtle / 25% --surface-canvas) and exact-length stroke-draw
 * checkmark animation. Backed by a native `sr-only` `<input type="checkbox">` so
 * `<label>` association, Spacebar toggle, and ARIA semantics stay 100% native.
 */
export function Checkbox({
  checked,
  onChange,
  disabled = false,
  ariaLabel,
  id,
  className = '',
}: CheckboxProps) {
  return (
    <span className={['relative inline-flex items-center justify-center shrink-0', className].join(' ')}>
      <input
        id={id}
        type="checkbox"
        checked={checked}
        disabled={disabled}
        aria-label={ariaLabel}
        onChange={(e) => onChange(e.target.checked)}
        className="peer sr-only"
      />
      <span
        aria-hidden="true"
        data-checked={checked ? 'true' : 'false'}
        data-disabled={disabled ? 'true' : 'false'}
        className={[
          'envoy-checkbox inline-flex items-center justify-center w-[18px] h-[18px] rounded-[6px]',
          'peer-focus-visible:outline-none peer-focus-visible:ring-2 peer-focus-visible:ring-[var(--accent)] peer-focus-visible:ring-offset-1',
          disabled ? 'opacity-50 cursor-not-allowed' : 'cursor-pointer',
        ].join(' ')}
      >
        <svg
          viewBox="0 0 12 12"
          className="w-3 h-3 fill-none pointer-events-none"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <path d="M2.2 6.3 4.8 8.9 9.8 3.3" />
        </svg>
      </span>
    </span>
  );
}
