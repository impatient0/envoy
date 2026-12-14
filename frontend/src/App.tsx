import { useCallback, useEffect, useState } from 'react';
import { BrowserRouter, Navigate, Route, Routes, useLocation } from 'react-router-dom';
import { adminApi, AdminApiError } from './api/client';
import type {
  AdminStatusResponse,
  PoliciesOverviewResponse,
  SessionResponse,
} from './api/types';
import { LoginView } from './features/auth/LoginView';
import { ContactDetailPage } from './features/contacts/ContactDetailPage';
import { ContactsPage } from './features/contacts/ContactsPage';
import { OwnerProfilePage } from './features/owner-profile/OwnerProfilePage';
import { OverviewPage } from './features/overview/OverviewPage';
import {
  DefaultsPage,
  ModifiersPage,
  ProfilesPage,
  QuarantinePage,
  ToolpacksPage,
} from './features/policies/TierPages';
import { DashboardShell } from './features/shell/DashboardShell';
import { StyleLibraryPage } from './features/style/StyleLibraryPage';
import { ThemeProvider } from './ui/theme';

export function DashboardApp() {
  const { pathname } = useLocation();
  const [session, setSession] = useState<SessionResponse | null>(null);
  const [bootLoading, setBootLoading] = useState(true);
  const [unavailableMessage, setUnavailableMessage] = useState<string | null>(null);

  const [status, setStatus] = useState<AdminStatusResponse | null>(null);
  const [policies, setPolicies] = useState<PoliciesOverviewResponse | null>(null);
  const [reloading, setReloading] = useState(false);
  const [reloadFeedback, setReloadFeedback] = useState<{
    tone: 'ok' | 'danger';
    message: string;
  } | null>(null);

  // Clear reload feedback automatically whenever the active route changes (ADR 0007 §6).
  useEffect(() => {
    setReloadFeedback(null);
  }, [pathname]);

  // Auto-dismiss ok reload feedback after 5s; keep danger banners until dismissed or navigated away (ADR 0007 §6).
  useEffect(() => {
    if (reloadFeedback?.tone !== 'ok') return;
    const timer = window.setTimeout(() => {
      setReloadFeedback(null);
    }, 5000);
    return () => window.clearTimeout(timer);
  }, [reloadFeedback]);

  const refreshData = useCallback(async () => {
    try {
      const [nextStatus, nextPolicies] = await Promise.all([
        adminApi.getStatus(),
        adminApi.getPolicies(),
      ]);
      setStatus(nextStatus);
      setPolicies(nextPolicies);
    } catch (err) {
      if (err instanceof AdminApiError && err.status === 401) {
        setSession({ authenticated: false });
      }
    }
  }, []);

  useEffect(() => {
    let cancelled = false;
    adminApi
      .getSession()
      .then((res) => {
        if (cancelled) return;
        setSession(res);
        setUnavailableMessage(null);
      })
      .catch((err) => {
        if (cancelled) return;
        if (err instanceof AdminApiError && err.status === 503) {
          setUnavailableMessage(err.message);
        }
        setSession({ authenticated: false });
      })
      .finally(() => {
        if (!cancelled) setBootLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    if (session?.authenticated) {
      void refreshData();
    }
  }, [session?.authenticated, refreshData]);

  const handleReloadPolicies = async () => {
    setReloading(true);
    setReloadFeedback(null);
    try {
      const res = await adminApi.reloadPolicies();
      if (res.error) {
        setReloadFeedback({ tone: 'danger', message: `Reload failed: ${res.error}` });
      } else {
        setReloadFeedback({
          tone: 'ok',
          message: res.changed
            ? `Reloaded policies.yaml (${res.primary_profiles} profiles, ${res.modifiers} modifiers).`
            : 'Reloaded policies.yaml (no baseline changes detected).',
        });
      }
      await refreshData();
    } catch (err) {
      setReloadFeedback({
        tone: 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to reload policies',
      });
    } finally {
      setReloading(false);
    }
  };

  const handleLogout = async () => {
    try {
      await adminApi.logout();
    } finally {
      setSession({ authenticated: false });
      setStatus(null);
      setPolicies(null);
      setReloadFeedback(null);
    }
  };

  if (bootLoading) {
    return (
      <div className="min-h-screen flex items-center justify-center bg-[var(--surface-canvas)] text-xs text-[var(--ink-muted)]">
        Checking admin session…
      </div>
    );
  }

  if (!session?.authenticated) {
    return (
      <LoginView
        unavailableMessage={unavailableMessage}
        onAuthenticated={(next) => {
          setUnavailableMessage(null);
          setSession(next);
        }}
      />
    );
  }

  return (
    <DashboardShell
      session={session}
      status={status}
      policies={policies}
      reloading={reloading}
      reloadFeedback={reloadFeedback}
      onDismissReloadFeedback={() => setReloadFeedback(null)}
      onReloadPolicies={handleReloadPolicies}
      onLogout={handleLogout}
    >
      <Routes>
        <Route path="/" element={<OverviewPage status={status} policies={policies} />} />
        <Route
          path="/defaults"
          element={<DefaultsPage policies={policies} onRefresh={refreshData} />}
        />
        <Route
          path="/owner-profile"
          element={<OwnerProfilePage onRefresh={refreshData} />}
        />
        <Route
          path="/profiles"
          element={<ProfilesPage policies={policies} onRefresh={refreshData} />}
        />
        <Route
          path="/modifiers"
          element={<ModifiersPage policies={policies} onRefresh={refreshData} />}
        />
        <Route
          path="/style-library"
          element={<StyleLibraryPage onPoliciesRefresh={refreshData} />}
        />
        <Route
          path="/style-library/:slug"
          element={<StyleLibraryPage onPoliciesRefresh={refreshData} />}
        />
        <Route
          path="/contacts"
          element={<ContactsPage policies={policies} onPoliciesRefresh={refreshData} />}
        />
        <Route
          path="/contacts/:chatId"
          element={<ContactDetailPage policies={policies} onPoliciesRefresh={refreshData} />}
        />
        <Route path="/toolpacks" element={<ToolpacksPage policies={policies} />} />
        <Route
          path="/quarantine"
          element={<QuarantinePage policies={policies} onRefresh={refreshData} />}
        />
        <Route path="*" element={<Navigate to="/" replace />} />
      </Routes>
    </DashboardShell>
  );
}

export function App() {
  return (
    <ThemeProvider>
      <BrowserRouter basename="/admin">
        <DashboardApp />
      </BrowserRouter>
    </ThemeProvider>
  );
}
