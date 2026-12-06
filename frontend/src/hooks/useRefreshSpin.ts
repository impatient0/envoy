import { useCallback, useState } from 'react';

/**
 * Triggers a guaranteed one-shot 360-degree CSS spin animation on Refresh/Reload icons
 * whenever the user clicks them, even if the underlying request resolves in milliseconds.
 */
export function useRefreshSpin(): { spinKey: number; triggerSpin: () => void } {
  const [spinKey, setSpinKey] = useState(0);
  const triggerSpin = useCallback(() => {
    setSpinKey((k) => k + 1);
  }, []);
  return { spinKey, triggerSpin };
}
