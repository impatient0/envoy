import { useState, type FormEvent } from 'react';
import { Eye, EyeOff, Lock } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { SessionResponse } from '../../api/types';
import { ThemePicker } from '../../ui/composites';
import { Banner, Button, Card, CardBody, CollapsibleReveal, TextInput } from '../../ui/primitives';

export function LoginView({
  unavailableMessage,
  onAuthenticated,
}: {
  unavailableMessage?: string | null;
  onAuthenticated: (session: SessionResponse) => void;
}) {
  const [token, setToken] = useState('');
  const [showToken, setShowToken] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (!token.trim()) {
      setError('Enter your ENVOY_ADMIN_TOKEN to sign in.');
      return;
    }
    setSubmitting(true);
    setError(null);
    try {
      const session = await adminApi.login(token.trim());
      setToken('');
      onAuthenticated(session);
    } catch (err) {
      if (err instanceof AdminApiError) {
        setError(err.message);
      } else {
        setError('Unable to reach Envoy admin API.');
      }
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="min-h-screen flex flex-col bg-[var(--surface-canvas)] text-[var(--ink-primary)]">
      <div className="flex justify-end p-4">
        <ThemePicker />
      </div>

      <div className="flex-1 flex items-center justify-center px-4 pb-16">
        <Card className="w-full max-w-md">
          <CardBody className="space-y-5 p-6">
            <div className="space-y-1.5">
              <div className="inline-flex items-center justify-center w-10 h-10 rounded-[var(--radius-panel)] bg-[var(--accent-soft)] text-[var(--accent-soft-ink)]">
                <Lock className="w-5 h-5" />
              </div>
              <h1 className="text-lg font-semibold tracking-tight">Envoy Admin Console</h1>
              <p className="text-xs text-[var(--ink-muted)] leading-relaxed">
                Sign in with <code className="font-mono">ENVOY_ADMIN_TOKEN</code> to manage 3-tier
                behavioral policies and contact settings. Session cookies are HttpOnly and never
                stored in browser storage.
              </p>
            </div>

            {unavailableMessage ? (
              <Banner tone="warn">
                <strong>Admin API unavailable (503):</strong> {unavailableMessage}. Configure{' '}
                <code className="font-mono">ENVOY_ADMIN_TOKEN</code> on Envoy to enable operator
                sign-in.
              </Banner>
            ) : (
              <form onSubmit={handleSubmit}>
                <CollapsibleReveal open={Boolean(error)} innerClassName="pb-4">
                  {error ? <Banner tone="danger">{error}</Banner> : null}
                </CollapsibleReveal>

                <div className="space-y-4">
                  <div className="space-y-1.5">
                  <label
                    htmlFor="admin-token-input"
                    className="block text-xs font-medium text-[var(--ink-primary)]"
                  >
                    Admin Token
                  </label>
                  <div className="relative">
                    <TextInput
                      id="admin-token-input"
                      mono
                      type={showToken ? 'text' : 'password'}
                      autoComplete="current-password"
                      value={token}
                      onChange={(e) => setToken(e.target.value)}
                      placeholder="Paste ENVOY_ADMIN_TOKEN…"
                      className="pr-10"
                    />
                    <button
                      type="button"
                      aria-label={showToken ? 'Hide token' : 'Show token'}
                      onClick={() => setShowToken((v) => !v)}
                      className="absolute right-2.5 top-1/2 -translate-y-1/2 p-1 text-[var(--ink-muted)] hover:text-[var(--ink-primary)] cursor-pointer"
                    >
                      {showToken ? <EyeOff className="w-4 h-4" /> : <Eye className="w-4 h-4" />}
                    </button>
                  </div>
                </div>

                  <Button
                    type="submit"
                    variant="primary"
                    size="md"
                    loading={submitting}
                    className="w-full"
                  >
                    Sign In
                  </Button>
                </div>
              </form>
            )}
          </CardBody>
        </Card>
      </div>
    </div>
  );
}
