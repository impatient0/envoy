import { useEffect, useRef } from 'react';

/**
 * Visibility-aware polling hook (ADR 0009 §3).
 * Runs {@code callback} on a fixed interval while {@code enabled} is true and the browser tab is
 * visible; automatically pauses while {@code document.hidden} is true and triggers a catch-up tick
 * as soon as the tab becomes visible again.
 */
export function useVisibilityInterval(
  callback: () => void | Promise<void>,
  delayMs: number,
  enabled = true,
): void {
  const savedCallback = useRef(callback);

  useEffect(() => {
    savedCallback.current = callback;
  }, [callback]);

  useEffect(() => {
    if (!enabled || delayMs <= 0) {
      return;
    }

    let timerId: number | null = null;
    let inFlight = false;

    const invoke = () => {
      if (inFlight || (typeof document !== 'undefined' && document.hidden)) {
        return;
      }
      inFlight = true;
      Promise.resolve(savedCallback.current()).finally(() => {
        inFlight = false;
      });
    };

    const startTimer = () => {
      if (timerId !== null) return;
      timerId = window.setInterval(invoke, delayMs);
    };

    const stopTimer = () => {
      if (timerId !== null) {
        window.clearInterval(timerId);
        timerId = null;
      }
    };

    const handleVisibilityChange = () => {
      if (typeof document === 'undefined') return;
      if (document.hidden) {
        stopTimer();
      } else {
        invoke();
        startTimer();
      }
    };

    if (typeof document === 'undefined' || !document.hidden) {
      startTimer();
    }

    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', handleVisibilityChange);
    }

    return () => {
      stopTimer();
      if (typeof document !== 'undefined') {
        document.removeEventListener('visibilitychange', handleVisibilityChange);
      }
    };
  }, [delayMs, enabled]);
}
