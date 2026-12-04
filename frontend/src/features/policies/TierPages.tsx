import { useState } from 'react';
import { Trash2 } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { formatShortTimestamp } from '../../api/policySections';
import type { PoliciesOverviewResponse, QuarantineWarning } from '../../api/types';
import { ConfirmDialog } from '../../ui/composites';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  EmptyState,
  SegmentedTabs,
} from '../../ui/primitives';
import { PolicyScopeEditor } from './PolicyScopeEditor';

export function DefaultsPage({
  policies,
  onRefresh,
}: {
  policies: PoliciesOverviewResponse | null;
  onRefresh: () => Promise<void>;
}) {
  if (!policies) return null;
  return (
    <PolicyScopeEditor
      scopeType="defaults"
      scopeKey="global"
      title="Global Defaults"
      subtitle="Baseline behavioral defaults inherited across all primary profiles unless overridden."
      fields={policies.defaults.fields}
      schema={policies.schema.defaults ?? []}
      toolpacks={policies.toolpacks}
      onSaved={onRefresh}
    />
  );
}

export function ProfilesPage({
  policies,
  onRefresh,
}: {
  policies: PoliciesOverviewResponse | null;
  onRefresh: () => Promise<void>;
}) {
  const names = policies ? Object.keys(policies.primary_profiles) : [];
  const [selected, setSelected] = useState<string>('');
  const activeName = names.includes(selected) ? selected : names[0] ?? '';

  if (!policies || !activeName) return null;
  const scope = policies.primary_profiles[activeName];

  const tabs = names.map((name) => ({
    id: name,
    label: name,
    count: policies.primary_profiles[name].fields.filter((f) => f.overridden).length,
  }));

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <SegmentedTabs
          options={tabs}
          value={activeName}
          onChange={setSelected}
          ariaLabel="Primary policy profiles"
        />
        <span className="text-xs text-[var(--ink-muted)]">
          Creating or removing profiles stays in <code className="font-mono">config/policies.yaml</code>
        </span>
      </div>

      <PolicyScopeEditor
        key={`primary_profile:${activeName}`}
        scopeType="primary_profile"
        scopeKey={activeName}
        title={`Profile: ${activeName}`}
        subtitle={
          scope.description?.trim() ||
          'Edits overlay this primary profile in SQLite while preserving YAML baseline inheritance.'
        }
        fields={scope.fields}
        schema={policies.schema.primary_profile ?? []}
        toolpacks={policies.toolpacks}
        onSaved={onRefresh}
      />
    </div>
  );
}

export function ModifiersPage({
  policies,
  onRefresh,
}: {
  policies: PoliciesOverviewResponse | null;
  onRefresh: () => Promise<void>;
}) {
  const names = policies ? Object.keys(policies.modifiers) : [];
  const [selected, setSelected] = useState<string>('');
  const activeName = names.includes(selected) ? selected : names[0] ?? '';

  if (!policies || !activeName) return null;
  const scope = policies.modifiers[activeName];

  const tabs = names.map((name) => ({
    id: name,
    label: name,
    count: policies.modifiers[name].fields.filter((f) => f.overridden).length,
  }));

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <SegmentedTabs
          options={tabs}
          value={activeName}
          onChange={setSelected}
          ariaLabel="Composable policy modifiers"
        />
        <span className="text-xs text-[var(--ink-muted)]">
          Modifiers are sparse overlays layered atop a contact’s primary profile
        </span>
      </div>

      <PolicyScopeEditor
        key={`modifier:${activeName}`}
        scopeType="modifier"
        scopeKey={activeName}
        title={`Modifier: ${activeName}`}
        subtitle={
          scope.description?.trim() ||
          'Only fields explicitly set on this modifier override the contact’s primary profile.'
        }
        fields={scope.fields}
        schema={policies.schema.modifier ?? []}
        toolpacks={policies.toolpacks}
        onSaved={onRefresh}
      />
    </div>
  );
}

export function ToolpacksPage({ policies }: { policies: PoliciesOverviewResponse | null }) {
  if (!policies) return null;
  const entries = Object.entries(policies.toolpacks);

  return (
    <div className="space-y-4">
      <div className="space-y-1">
        <h1 className="text-lg font-semibold tracking-tight">Toolpacks (Read-Only)</h1>
        <p className="text-xs text-[var(--ink-muted)]">
          Defined in <code className="font-mono">config/policies.yaml</code>. Profiles and chats
          reference a toolpack name to bound which dialog tools the LLM may invoke.
        </p>
      </div>

      <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
        {entries.map(([name, tools]) => (
          <Card key={name}>
            <CardHeader
              title={<span className="font-mono">{name}</span>}
              actions={<Badge tone="neutral" mono>{tools.length} tools</Badge>}
            />
            <CardBody>
              {tools.length === 0 ? (
                <div className="text-xs text-[var(--ink-muted)] italic">No tools granted</div>
              ) : (
                <div className="flex flex-wrap gap-1.5">
                  {tools.map((tool) => (
                    <Badge key={tool} tone="accent" mono>
                      {tool}
                    </Badge>
                  ))}
                </div>
              )}
            </CardBody>
          </Card>
        ))}
      </div>
    </div>
  );
}

export function QuarantinePage({
  policies,
  onRefresh,
}: {
  policies: PoliciesOverviewResponse | null;
  onRefresh: () => Promise<void>;
}) {
  const [target, setTarget] = useState<QuarantineWarning | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  if (!policies) return null;
  const warnings = policies.quarantine_warnings;

  const handleDelete = async () => {
    if (!target) return;
    setDeleting(true);
    setError(null);
    try {
      await adminApi.resetPolicyField(target.scope_type, target.scope_key, target.field_path);
      setTarget(null);
      await onRefresh();
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to delete quarantined row');
    } finally {
      setDeleting(false);
    }
  };

  return (
    <div className="space-y-4">
      <div className="space-y-1">
        <h1 className="text-lg font-semibold tracking-tight">Quarantined Overrides</h1>
        <p className="text-xs text-[var(--ink-muted)]">
          Overrides that failed validation against the current{' '}
          <code className="font-mono">config/policies.yaml</code> baseline were safely skipped
          without breaking startup.
        </p>
      </div>

      {error ? <Banner tone="danger">{error}</Banner> : null}

      {warnings.length === 0 ? (
        <EmptyState
          title="No quarantined overrides"
          description="All active SQLite policy overrides validate cleanly against the YAML baseline."
        />
      ) : (
        <div className="space-y-3">
          {warnings.map((w) => (
            <Card key={`${w.scope_type}:${w.scope_key}:${w.field_path}`}>
              <CardBody className="p-4 flex flex-wrap items-start justify-between gap-4">
                <div className="space-y-1.5 min-w-0">
                  <div className="flex flex-wrap items-center gap-2">
                    <Badge tone="warn" mono>
                      {w.scope_type}:{w.scope_key}
                    </Badge>
                    <span className="text-xs font-mono font-semibold">{w.field_path}</span>
                    <Badge tone="neutral">
                      {w.updated_by} · {formatShortTimestamp(w.updated_at)}
                    </Badge>
                  </div>
                  <div className="text-xs text-[var(--danger-ink)]">{w.reason}</div>
                  <div className="text-xs text-[var(--ink-muted)]">
                    Stored value: <code className="font-mono">{w.value_json}</code>
                  </div>
                </div>
                <Button
                  variant="danger-soft"
                  size="sm"
                  icon={<Trash2 className="w-3.5 h-3.5" />}
                  onClick={() => setTarget(w)}
                >
                  Delete Row
                </Button>
              </CardBody>
            </Card>
          ))}
        </div>
      )}

      <ConfirmDialog
        open={target !== null}
        title="Delete quarantined override?"
        description={
          target ? (
            <>
              Permanently remove <code className="font-mono">{target.field_path}</code> from{' '}
              <code className="font-mono">
                {target.scope_type}:{target.scope_key}
              </code>
              .
            </>
          ) : null
        }
        confirmLabel="Delete Row"
        loading={deleting}
        onCancel={() => setTarget(null)}
        onConfirm={handleDelete}
      />
    </div>
  );
}
