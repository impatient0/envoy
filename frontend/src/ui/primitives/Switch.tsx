export interface SwitchProps {
  checked: boolean;
  onChange: (next: boolean) => void;
  disabled?: boolean;
  ariaLabel: string;
}

/**
 * Animated toggle switch using a gentle spring transform (Option 2 in Gear 1 UI study).
 */
export function Switch({ checked, onChange, disabled = false, ariaLabel }: SwitchProps) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={ariaLabel}
      disabled={disabled}
      onClick={() => onChange(!checked)}
      className={[
        'relative inline-flex items-center w-[42px] h-6 p-[3px] rounded-full transition-colors duration-200 cursor-pointer shrink-0',
        'focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)] focus-visible:ring-offset-1',
        'disabled:opacity-50 disabled:cursor-not-allowed',
        checked ? 'bg-[var(--accent)]' : 'bg-[var(--border-strong)]',
      ].join(' ')}
    >
      <span
        className={[
          'block w-[18px] h-[18px] rounded-full bg-white shadow-sm',
          'transition-transform duration-[260ms] ease-[cubic-bezier(0.34,1.56,0.64,1)]',
          checked ? 'translate-x-[18px]' : 'translate-x-0',
        ].join(' ')}
      />
    </button>
  );
}
