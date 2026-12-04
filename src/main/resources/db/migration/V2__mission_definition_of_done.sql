-- Extend missions and directives for definition_of_done, completion/quorum policies, evidence provenance, and wrap-up mode (ADR 0004 §5).

ALTER TABLE missions ADD COLUMN definition_of_done TEXT;
ALTER TABLE missions ADD COLUMN completion_mode TEXT NOT NULL DEFAULT 'collect_all';
ALTER TABLE missions ADD COLUMN quorum_count INTEGER;
ALTER TABLE missions ADD COLUMN urgency TEXT NOT NULL DEFAULT 'normal';
ALTER TABLE missions ADD COLUMN notify_on_progress INTEGER NOT NULL DEFAULT 0;

CREATE INDEX idx_missions_status_deadline ON missions (status, deadline_at);

ALTER TABLE directives ADD COLUMN definition_of_done TEXT;
ALTER TABLE directives ADD COLUMN evidence_msg_id INTEGER;
ALTER TABLE directives ADD COLUMN evidence_quote TEXT;
ALTER TABLE directives ADD COLUMN display_name TEXT;
ALTER TABLE directives ADD COLUMN wrap_up_only INTEGER NOT NULL DEFAULT 0;
