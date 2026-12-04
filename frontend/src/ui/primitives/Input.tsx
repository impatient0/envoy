import type { InputHTMLAttributes, TextareaHTMLAttributes } from 'react';

const BASE_CONTROL_CLASSES = [
  'bg-[var(--surface-card)] text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)]/70',
  'border border-[var(--border-strong)] rounded-[var(--radius-ctrl)]',
  'focus:outline-none focus:border-[var(--accent)] focus:ring-2 focus:ring-[var(--accent-soft)]',
  'disabled:opacity-55 disabled:cursor-not-allowed transition-colors',
].join(' ');

export interface TextInputProps extends InputHTMLAttributes<HTMLInputElement> {
  mono?: boolean;
}

export function TextInput({ mono = false, className = '', ...rest }: TextInputProps) {
  return (
    <input
      className={[
        BASE_CONTROL_CLASSES,
        'h-9 px-3 text-sm w-full',
        mono ? 'font-mono text-xs' : '',
        className,
      ].join(' ')}
      {...rest}
    />
  );
}

export function TextArea({
  mono = false,
  className = '',
  ...rest
}: TextareaHTMLAttributes<HTMLTextAreaElement> & { mono?: boolean }) {
  return (
    <textarea
      className={[
        BASE_CONTROL_CLASSES,
        'p-3 text-sm w-full leading-relaxed',
        mono ? 'font-mono text-xs' : '',
        className,
      ].join(' ')}
      {...rest}
    />
  );
}
