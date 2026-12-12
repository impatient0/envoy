import { describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { Banner, CollapsibleReveal } from '../ui/primitives';

describe('CollapsibleReveal', () => {
  it('renders empty and inert when initially closed with null children', () => {
    render(
      <CollapsibleReveal open={false} innerClassName="pt-4" testId="reveal">
        {null}
      </CollapsibleReveal>,
    );

    const outer = screen.getByTestId('reveal');
    expect(outer).toHaveClass('envoy-collapse');
    expect(outer).toHaveAttribute('data-open', 'false');
    expect(outer).toHaveAttribute('aria-hidden', 'true');

    const inner = outer.querySelector('.envoy-collapse-inner');
    expect(inner).not.toBeNull();
    expect(inner).toHaveAttribute('inert');
    expect(inner?.textContent).toBe('');
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
  });

  it('retains banner text during close transition and clears on transitionEnd', () => {
    const { rerender } = render(
      <CollapsibleReveal open={true} innerClassName="pb-4" testId="reveal">
        <Banner tone="danger">Failed to save changes</Banner>
      </CollapsibleReveal>,
    );

    const outer = screen.getByTestId('reveal');
    const inner = outer.querySelector('.envoy-collapse-inner');
    expect(outer).toHaveAttribute('data-open', 'true');
    expect(outer).not.toHaveAttribute('aria-hidden');
    expect(inner).not.toHaveAttribute('inert');
    expect(screen.getByText('Failed to save changes')).toBeInTheDocument();

    // Closing while clearing children keeps the text mounted during the collapse animation.
    rerender(
      <CollapsibleReveal open={false} innerClassName="pb-4" testId="reveal">
        {null}
      </CollapsibleReveal>,
    );

    expect(outer).toHaveAttribute('data-open', 'false');
    expect(outer).toHaveAttribute('aria-hidden', 'true');
    expect(inner).toHaveAttribute('inert');
    expect(screen.getByText('Failed to save changes')).toBeInTheDocument();

    // Once transitionEnd fires on the outer container, retained children are cleaned up.
    fireEvent.transitionEnd(outer);
    expect(screen.queryByText('Failed to save changes')).not.toBeInTheDocument();
  });

  it('clears retained exit text via fallback timer when transitionEnd does not fire', () => {
    vi.useFakeTimers();
    try {
      const { rerender } = render(
        <CollapsibleReveal open={true} testId="reveal">
          <Banner tone="ok">Saved</Banner>
        </CollapsibleReveal>,
      );

      expect(screen.getByText('Saved')).toBeInTheDocument();

      rerender(
        <CollapsibleReveal open={false} testId="reveal">
          {null}
        </CollapsibleReveal>,
      );
      expect(screen.getByText('Saved')).toBeInTheDocument();

      act(() => {
        vi.advanceTimersByTime(250);
      });
      expect(screen.queryByText('Saved')).not.toBeInTheDocument();
    } finally {
      vi.useRealTimers();
    }
  });

  it('toggles data-open and inert cleanly for persistent panel children', () => {
    const { rerender } = render(
      <CollapsibleReveal open={false} innerClassName="pt-2.5" testId="panel-reveal">
        <div>Advanced Controls</div>
      </CollapsibleReveal>,
    );

    const outer = screen.getByTestId('panel-reveal');
    const inner = outer.querySelector('.envoy-collapse-inner');
    expect(outer).toHaveAttribute('data-open', 'false');
    expect(inner).toHaveAttribute('inert');
    expect(screen.getByText('Advanced Controls')).toBeInTheDocument();

    rerender(
      <CollapsibleReveal open={true} innerClassName="pt-2.5" testId="panel-reveal">
        <div>Advanced Controls</div>
      </CollapsibleReveal>,
    );

    expect(outer).toHaveAttribute('data-open', 'true');
    expect(inner).not.toHaveAttribute('inert');
  });
});
