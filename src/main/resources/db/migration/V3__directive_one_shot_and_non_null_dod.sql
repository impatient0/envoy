-- Enforce non-null definition_of_done on missions and directives, coalesce legacy NULL/blank rows,
-- and add directives.one_shot for deterministic one-shot send completion (ADR 0004 §5).

CREATE TABLE missions_new (
    mission_id          TEXT    PRIMARY KEY,
    objective           TEXT    NOT NULL,
    definition_of_done  TEXT    NOT NULL,
    completion_mode     TEXT    NOT NULL DEFAULT 'collect_all',
    quorum_count        INTEGER,
    urgency             TEXT    NOT NULL DEFAULT 'normal',
    notify_on_progress  INTEGER NOT NULL DEFAULT 0,
    context_notes       TEXT,
    status              TEXT    NOT NULL DEFAULT 'active',
    deadline_at         TEXT,
    report_summary      TEXT,
    created_at          TEXT    NOT NULL,
    updated_at          TEXT    NOT NULL,
    completed_at        TEXT
);

INSERT INTO missions_new (
    mission_id, objective, definition_of_done, completion_mode, quorum_count,
    urgency, notify_on_progress, context_notes, status, deadline_at,
    report_summary, created_at, updated_at, completed_at
)
SELECT
    mission_id,
    objective,
    CASE
        WHEN definition_of_done IS NULL OR TRIM(definition_of_done) = '' THEN 'infer from objective'
        ELSE TRIM(definition_of_done)
    END,
    completion_mode,
    quorum_count,
    urgency,
    notify_on_progress,
    context_notes,
    status,
    deadline_at,
    report_summary,
    created_at,
    updated_at,
    completed_at
FROM missions;

CREATE TABLE directives_new (
    directive_id        TEXT    PRIMARY KEY,
    mission_id          TEXT    REFERENCES missions_new (mission_id) ON DELETE CASCADE,
    chat_id             INTEGER NOT NULL,
    display_name        TEXT,
    instruction         TEXT    NOT NULL,
    definition_of_done  TEXT    NOT NULL,
    one_shot            INTEGER NOT NULL DEFAULT 0,
    status              TEXT    NOT NULL DEFAULT 'active',
    outcome_summary     TEXT,
    evidence_msg_id     INTEGER,
    evidence_quote      TEXT,
    wrap_up_only        INTEGER NOT NULL DEFAULT 0,
    deadline_at         TEXT,
    created_at          TEXT    NOT NULL,
    updated_at          TEXT    NOT NULL,
    resolved_at         TEXT
);

INSERT INTO directives_new (
    directive_id, mission_id, chat_id, display_name, instruction, definition_of_done,
    one_shot, status, outcome_summary, evidence_msg_id, evidence_quote, wrap_up_only,
    deadline_at, created_at, updated_at, resolved_at
)
SELECT
    directive_id,
    mission_id,
    chat_id,
    display_name,
    instruction,
    CASE
        WHEN definition_of_done IS NULL OR TRIM(definition_of_done) = '' THEN 'infer from objective'
        ELSE TRIM(definition_of_done)
    END,
    0,
    status,
    outcome_summary,
    evidence_msg_id,
    evidence_quote,
    wrap_up_only,
    deadline_at,
    created_at,
    updated_at,
    resolved_at
FROM directives;

-- Drop child table before parent so PRAGMA foreign_keys = ON never triggers ON DELETE CASCADE on directives_new.
DROP TABLE directives;
DROP TABLE missions;

ALTER TABLE missions_new RENAME TO missions;
ALTER TABLE directives_new RENAME TO directives;

CREATE INDEX idx_missions_status ON missions (status);
CREATE INDEX idx_missions_status_deadline ON missions (status, deadline_at);
CREATE INDEX idx_directives_chat_status ON directives (chat_id, status);
CREATE INDEX idx_directives_mission_id ON directives (mission_id);
