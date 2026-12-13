import { useState, type ReactNode } from 'react';
import { NavLink, useNavigate } from 'react-router-dom';
import {
  AlertTriangle,
  BookOpen,
  FileCode2,
  Layers,
  LayoutDashboard,
  LogOut,
  Menu,
  RefreshCw,
  Sliders,
  Sparkles,
  UserRound,
  Users,
  Wrench,
  X,
} from 'lucide-react';
import type {
  AdminStatusResponse,
  PoliciesOverviewResponse,
  SessionResponse,
} from '../../api/types';
import { formatRemainingDuration, formatShortTimestamp } from '../../api/policySections';
import { useRefreshSpin } from '../../hooks/useRefreshSpin';
import { ThemePicker } from '../../ui/composites';
import { Badge, Banner, Button, CollapsibleReveal } from '../../ui/primitives';
import { YamlExportModal } from '../policies/YamlExportModal';

export interface DashboardShellProps {
  session: SessionResponse;
  status: AdminStatusResponse | null;
  policies: PoliciesOverviewResponse | null;
  reloading: boolean;
  reloadFeedback: { tone: 'ok' | 'danger'; message: string } | null;
  onDismissReloadFeedback?: () => void;
  onReloadPolicies: () => void;
  onLogout: () => void;
  children: ReactNode;
}

export function DashboardShell({
  session,
  status,
  policies,
  reloading,
  reloadFeedback,
  onDismissReloadFeedback,
  onReloadPolicies,
  onLogout,
  children,
}: DashboardShellProps) {
  const navigate = useNavigate();
  const [mobileNavOpen, setMobileNavOpen] = useState(false);
  const [yamlModalOpen, setYamlModalOpen] = useState(false);
  const { spinKey: reloadSpinKey, triggerSpin: triggerReloadSpin } = useRefreshSpin();

  const quarantineCount = policies?.quarantine_warnings.length ?? 0;

  const navLinkClass = ({ isActive }: { isActive: boolean }) =>
    [
      'flex items-center justify-between gap-2 px-3 py-2 rounded-[var(--radius-ctrl)] text-xs font-medium transition-colors',
      isActive
        ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)]'
        : 'text-[var(--ink-primary)] hover:bg-[var(--surface-subtle)]',
    ].join(' ');

  const renderNav = () => (
    <nav className="space-y-5" aria-label="Primary navigation">
      <div className="space-y-1">
        <NavLink to="/" end className={navLinkClass} onClick={() => setMobileNavOpen(false)}>
          <span className="flex items-center gap-2.5">
            <LayoutDashboard className="w-4 h-4 shrink-0" />
            <span>Overview</span>
          </span>
        </NavLink>
      </div>

      <div className="space-y-1">
        <div className="px-3 text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
          Global
        </div>
        <NavLink to="/defaults" className={navLinkClass} onClick={() => setMobileNavOpen(false)}>
          <span className="flex items-center gap-2.5">
            <Sliders className="w-4 h-4 shrink-0" />
            <span>Defaults</span>
          </span>
        </NavLink>
        <NavLink
          to="/owner-profile"
          className={navLinkClass}
          onClick={() => setMobileNavOpen(false)}
        >
          <span className="flex items-center gap-2.5">
            <UserRound className="w-4 h-4 shrink-0" />
            <span>Owner Profile</span>
          </span>
        </NavLink>
      </div>

      <div className="space-y-1">
        <div className="px-3 text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
          Templates
        </div>
        <NavLink to="/profiles" className={navLinkClass} onClick={() => setMobileNavOpen(false)}>
          <span className="flex items-center gap-2.5">
            <Layers className="w-4 h-4 shrink-0" />
            <span>Profiles</span>
          </span>
        </NavLink>
        <NavLink to="/modifiers" className={navLinkClass} onClick={() => setMobileNavOpen(false)}>
          <span className="flex items-center gap-2.5">
            <Sparkles className="w-4 h-4 shrink-0" />
            <span>Modifiers</span>
          </span>
        </NavLink>
        <NavLink
          to="/style-library"
          className={navLinkClass}
          onClick={() => setMobileNavOpen(false)}
        >
          <span className="flex items-center gap-2.5">
            <BookOpen className="w-4 h-4 shrink-0" />
            <span>Style Library</span>
          </span>
        </NavLink>
      </div>

      <div className="space-y-1">
        <div className="px-3 text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
          Contacts
        </div>
        <NavLink to="/contacts" className={navLinkClass} onClick={() => setMobileNavOpen(false)}>
          <span className="flex items-center gap-2.5">
            <Users className="w-4 h-4 shrink-0" />
            <span>Contacts</span>
          </span>
        </NavLink>
      </div>

      <div className="space-y-1">
        <div className="px-3 text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
          System
        </div>
        <NavLink to="/toolpacks" className={navLinkClass} onClick={() => setMobileNavOpen(false)}>
          <span className="flex items-center gap-2.5">
            <Wrench className="w-4 h-4 shrink-0" />
            <span>Toolpacks</span>
          </span>
          <Badge tone="neutral">ro</Badge>
        </NavLink>
        <NavLink to="/quarantine" className={navLinkClass} onClick={() => setMobileNavOpen(false)}>
          <span className="flex items-center gap-2.5">
            <AlertTriangle className="w-4 h-4 shrink-0" />
            <span>Quarantine</span>
          </span>
          {quarantineCount > 0 ? <Badge tone="warn">{quarantineCount}</Badge> : null}
        </NavLink>
      </div>

      <div className="pt-4 border-t border-[var(--border-subtle)] px-3 space-y-1 text-[11px] text-[var(--ink-muted)]">
        <div>
          Session: <span className="font-mono">{session.auth_method ?? 'cookie'}</span>
        </div>
        {session.expires_at ? (
          <div title={`Expires at ${session.expires_at} (${formatShortTimestamp(session.expires_at)})`}>
            Expires:{' '}
            <span className="font-mono">
              {formatRemainingDuration(session.expires_at, status?.timestamp) ??
                formatShortTimestamp(session.expires_at)}
            </span>
          </div>
        ) : null}
      </div>
    </nav>
  );

  return (
    <div className="min-h-screen flex flex-col bg-[var(--surface-canvas)] text-[var(--ink-primary)]">
      {/* Top Bar */}
      <header className="sticky top-0 z-30 bg-[var(--surface-card)]/95 backdrop-blur-sm border-b border-[var(--border-subtle)]">
        <div className="max-w-[1440px] mx-auto px-4 sm:px-6 h-14 flex items-center justify-between gap-3">
          <div className="flex items-center gap-3 min-w-0">
            <button
              type="button"
              aria-label="Toggle navigation menu"
              onClick={() => setMobileNavOpen((v) => !v)}
              className="lg:hidden p-1.5 rounded-[var(--radius-ctrl)] hover:bg-[var(--surface-subtle)] cursor-pointer"
            >
              {mobileNavOpen ? <X className="w-5 h-5" /> : <Menu className="w-5 h-5" />}
            </button>

            <button
              type="button"
              onClick={() => navigate('/')}
              className="flex items-center gap-2 font-semibold tracking-tight text-sm cursor-pointer"
            >
              <span className="inline-flex items-center justify-center w-7 h-7 rounded-[var(--radius-ctrl)] bg-[var(--accent)] text-[var(--accent-ink)] text-xs font-bold">
                E
              </span>
              <span>Envoy</span>
              <span className="hidden sm:inline text-xs font-normal text-[var(--ink-muted)]">
                Admin Console
              </span>
            </button>

            {status ? (
              <div className="hidden xl:flex items-center gap-2 pl-4 ml-2 border-l border-[var(--border-subtle)]">
                <Badge tone="neutral" mono>
                  {status.active_dialog_actors} actors
                </Badge>
                <Badge tone="neutral" mono>
                  {status.pending_wakes} wakes
                </Badge>
                <Badge tone="neutral" mono>
                  {status.pending_shadow_drafts} drafts
                </Badge>
                <Badge tone="ok" mono>
                  {Math.round(status.telemetry_24h.cache_hit_ratio * 100)}% cache
                </Badge>
              </div>
            ) : null}
          </div>

          <div className="flex items-center gap-1.5">
            <Button
              variant="secondary"
              size="sm"
              disabled={reloading}
              onClick={() => {
                triggerReloadSpin();
                onReloadPolicies();
              }}
              icon={
                <RefreshCw
                  key={reloadSpinKey}
                  className={`w-3.5 h-3.5 ${reloading ? 'animate-spin' : reloadSpinKey > 0 ? 'envoy-spin-once' : ''}`}
                />
              }
            >
              <span className="hidden sm:inline">Reload YAML</span>
            </Button>
            <Button
              variant="ghost"
              size="sm"
              onClick={() => setYamlModalOpen(true)}
              icon={<FileCode2 className="w-3.5 h-3.5" />}
            >
              <span className="hidden sm:inline">Effective YAML</span>
            </Button>
            <ThemePicker />
            <Button
              variant="ghost"
              size="sm"
              onClick={onLogout}
              icon={<LogOut className="w-3.5 h-3.5" />}
              aria-label="Sign out"
            >
              <span className="hidden md:inline">Sign out</span>
            </Button>
          </div>
        </div>
      </header>

      {/* Mobile Nav Drawer */}
      <CollapsibleReveal open={mobileNavOpen} className="lg:hidden">
        <div className="border-b border-[var(--border-subtle)] bg-[var(--surface-card)] px-4 py-4">
          {renderNav()}
        </div>
      </CollapsibleReveal>

      {/* Main Content Area */}
      <div className="flex-1 max-w-[1440px] w-full mx-auto px-4 sm:px-6 py-6 flex gap-6">
        <aside className="hidden lg:block w-56 shrink-0">
          <div className="sticky top-20 p-3 rounded-[var(--radius-card)] bg-[var(--surface-card)] border border-[var(--border-subtle)] shadow-[var(--shadow-card)]">
            {renderNav()}
          </div>
        </aside>

        <main className="flex-1 min-w-0">
          <CollapsibleReveal open={quarantineCount > 0} innerClassName="pb-5">
            {quarantineCount > 0 ? (
              <Banner
                tone="warn"
                action={
                  <Button variant="secondary" size="sm" onClick={() => navigate('/quarantine')}>
                    Review Quarantine
                  </Button>
                }
              >
                <strong>
                  {quarantineCount} quarantined policy override{quarantineCount === 1 ? '' : 's'}
                </strong>{' '}
                skipped after YAML validation to keep Envoy bootable.
              </Banner>
            ) : null}
          </CollapsibleReveal>

          <CollapsibleReveal open={Boolean(reloadFeedback)} innerClassName="pb-5">
            {reloadFeedback ? (
              <Banner
                tone={reloadFeedback.tone}
                onDismiss={onDismissReloadFeedback}
                dismissLabel="Dismiss reload notification"
              >
                {reloadFeedback.message}
              </Banner>
            ) : null}
          </CollapsibleReveal>

          {children}
        </main>
      </div>

      <YamlExportModal open={yamlModalOpen} onClose={() => setYamlModalOpen(false)} />
    </div>
  );
}
