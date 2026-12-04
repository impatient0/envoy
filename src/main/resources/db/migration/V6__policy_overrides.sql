-- Sparse leaf-path policy_overrides overlay, migration of chat_settings.mode_override,
-- chat_settings rebuild without mode_override, and scheduled_wakes.raw_wake_at (ADR 0007 §1, §3).

CREATE TABLE policy_overrides (
    scope_type  TEXT NOT NULL CHECK (scope_type IN ('defaults', 'primary_profile', 'modifier', 'chat')),
    scope_key   TEXT NOT NULL,
    field_path  TEXT NOT NULL,
    value_json  TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    updated_by  TEXT NOT NULL,
    PRIMARY KEY (scope_type, scope_key, field_path)
);

CREATE INDEX idx_policy_overrides_scope ON policy_overrides (scope_type, scope_key);

INSERT INTO policy_overrides (scope_type, scope_key, field_path, value_json, updated_at, updated_by)
SELECT
    'chat',
    CAST(chat_id AS TEXT),
    'mode',
    '"' || mode_override || '"',
    updated_at,
    'migration'
FROM chat_settings
WHERE mode_override IS NOT NULL AND TRIM(mode_override) != '';

CREATE TABLE chat_settings_new (
    chat_id                 INTEGER PRIMARY KEY,
    tags_json               TEXT    NOT NULL DEFAULT '[]',
    external_peer_id        TEXT,
    autonomy_paused         INTEGER NOT NULL DEFAULT 0 CHECK (autonomy_paused IN (0, 1)),
    autonomy_paused_reason  TEXT,
    paused_at               TEXT,
    created_at              TEXT    NOT NULL,
    updated_at              TEXT    NOT NULL
);

INSERT INTO chat_settings_new (
    chat_id, tags_json, external_peer_id,
    autonomy_paused, autonomy_paused_reason, paused_at,
    created_at, updated_at
)
SELECT
    chat_id, tags_json, external_peer_id,
    autonomy_paused, autonomy_paused_reason, paused_at,
    created_at, updated_at
FROM chat_settings;

DROP TABLE chat_settings;
ALTER TABLE chat_settings_new RENAME TO chat_settings;

ALTER TABLE scheduled_wakes ADD COLUMN raw_wake_at TEXT;
UPDATE scheduled_wakes SET raw_wake_at = wake_at WHERE raw_wake_at IS NULL;
