import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it } from 'vitest';
import { ThemePicker } from '../ui/composites';
import { ThemeProvider } from '../ui/theme';

describe('ThemeProvider & ThemePicker', () => {
  beforeEach(() => {
    window.localStorage.clear();
    delete document.documentElement.dataset.palette;
    delete document.documentElement.dataset.theme;
  });

  it('defaults to nordic palette and system appearance, and updates dataset + localStorage', async () => {
    const user = userEvent.setup();
    render(
      <ThemeProvider>
        <ThemePicker />
      </ThemeProvider>,
    );

    expect(document.documentElement.dataset.palette).toBe('nordic');
    expect(document.documentElement.dataset.theme).toBe('light');

    await user.click(screen.getByRole('button', { name: 'Theme settings' }));
    await user.click(screen.getByRole('button', { name: 'Dark' }));
    await user.click(screen.getByRole('button', { name: /Warm Stone/i }));

    expect(document.documentElement.dataset.theme).toBe('dark');
    expect(document.documentElement.dataset.palette).toBe('stone');
    expect(window.localStorage.getItem('envoy.admin.appearance')).toBe('dark');
    expect(window.localStorage.getItem('envoy.admin.palette')).toBe('stone');
  });
});
