import { useEffect, useRef, useState, type ReactNode } from 'react';

export interface CollapsibleRevealProps {
  /** Whether the collapsible region is expanded and visible. */
  open: boolean;
  /**
   * Content rendered inside the animated region.
   * When `open` transitions from `true` to `false` and `children` becomes nullish,
   * the last non-nullish children are retained until the collapse transition finishes
   * so banner/feedback text does not disappear before the container closes.
   */
  children: ReactNode;
  /** Extra classes applied to the outer `.envoy-collapse` grid container. */
  className?: string;
  /**
   * Extra classes applied to an inner wrapper inside `.envoy-collapse-inner`.
   * Use this for vertical padding (`pt-*` / `pb-*`) so spacing collapses smoothly to 0px
   * with zero phantom collapsed margins.
   */
  innerClassName?: string;
  /** Optional `data-testid` forwarded to the outer `.envoy-collapse` element. */
  testId?: string;
}

const CLOSE_CLEANUP_FALLBACK_MS = 230;

function hasRenderableContent(node: ReactNode): boolean {
  return node !== null && node !== undefined && node !== false;
}

/**
 * Reusable CSS `grid-template-rows` + `opacity` reveal primitive backed by `.envoy-collapse`
 * in `tokens.css` (respects `prefers-reduced-motion`, prevents Tab focus while closed via `inert`,
 * and retains exit text during close transitions).
 */
export function CollapsibleReveal({
  open,
  children,
  className,
  innerClassName,
  testId,
}: CollapsibleRevealProps) {
  const [retained, setRetained] = useState<ReactNode>(() => (open ? children : null));
  const innerRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (open) {
      setRetained(children);
      return;
    }
    if (!hasRenderableContent(children)) {
      const timer = window.setTimeout(() => {
        setRetained(null);
      }, CLOSE_CLEANUP_FALLBACK_MS);
      return () => window.clearTimeout(timer);
    }
    setRetained(children);
  }, [open, children]);

  useEffect(() => {
    const el = innerRef.current as (HTMLDivElement & { inert?: boolean }) | null;
    if (!el) return;
    if (open) {
      el.inert = false;
      el.removeAttribute('inert');
    } else {
      el.inert = true;
      el.setAttribute('inert', '');
    }
  }, [open]);

  const renderedChildren = open
    ? children
    : hasRenderableContent(children)
      ? children
      : retained;

  const handleTransitionEnd = (e: React.TransitionEvent<HTMLDivElement>) => {
    if (e.target !== e.currentTarget) return;
    if (!open && !hasRenderableContent(children)) {
      setRetained(null);
    }
  };

  return (
    <div
      data-open={open ? 'true' : 'false'}
      data-testid={testId}
      aria-hidden={open ? undefined : true}
      onTransitionEnd={handleTransitionEnd}
      className={className ? `envoy-collapse ${className}` : 'envoy-collapse'}
    >
      <div ref={innerRef} className="envoy-collapse-inner">
        {renderedChildren !== null && renderedChildren !== undefined && renderedChildren !== false ? (
          innerClassName ? (
            <div className={innerClassName}>{renderedChildren}</div>
          ) : (
            renderedChildren
          )
        ) : null}
      </div>
    </div>
  );
}
