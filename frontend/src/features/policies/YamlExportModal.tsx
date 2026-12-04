import { useEffect, useState } from 'react';
import { Check, Copy, Download } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { Banner, Button, Modal } from '../../ui/primitives';

export function YamlExportModal({
  open,
  onClose,
}: {
  open: boolean;
  onClose: () => void;
}) {
  const [yaml, setYaml] = useState<string>('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    if (!open) return;
    let cancelled = false;
    setLoading(true);
    setError(null);
    adminApi
      .exportEffectiveYaml()
      .then((text) => {
        if (!cancelled) setYaml(text);
      })
      .catch((err) => {
        if (!cancelled) {
          setError(err instanceof AdminApiError ? err.message : 'Failed to load effective YAML');
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [open]);

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(yaml);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1800);
    } catch {
      // Clipboard API may be unavailable in insecure contexts.
    }
  };

  const handleDownload = () => {
    const blob = new Blob([yaml], { type: 'application/yaml;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = 'policies-effective.yaml';
    link.click();
    URL.revokeObjectURL(url);
  };

  return (
    <Modal
      open={open}
      onClose={onClose}
      size="xl"
      title="Effective Policy YAML"
      description="Read-only merged view of config/policies.yaml + active SQLite policy_overrides."
      footer={
        <>
          <Button
            variant="secondary"
            size="sm"
            disabled={!yaml}
            onClick={handleCopy}
            icon={copied ? <Check className="w-3.5 h-3.5" /> : <Copy className="w-3.5 h-3.5" />}
          >
            {copied ? 'Copied' : 'Copy YAML'}
          </Button>
          <Button
            variant="primary"
            size="sm"
            disabled={!yaml}
            onClick={handleDownload}
            icon={<Download className="w-3.5 h-3.5" />}
          >
            Download policies-effective.yaml
          </Button>
        </>
      }
    >
      {error ? (
        <Banner tone="danger">{error}</Banner>
      ) : loading ? (
        <div className="py-10 text-center text-xs text-[var(--ink-muted)]">Loading merged YAML…</div>
      ) : (
        <pre className="p-4 rounded-[var(--radius-panel)] bg-[var(--surface-subtle)] border border-[var(--border-subtle)] text-xs font-mono text-[var(--ink-primary)] overflow-x-auto leading-relaxed">
          {yaml}
        </pre>
      )}
    </Modal>
  );
}
