-- Envoy-owned per-chat settings, tags, access mode overrides, Honcho external peer links,
-- and autonomy pause latches (ADR 0006 §2).

CREATE TABLE chat_settings (
    chat_id                 INTEGER PRIMARY KEY,
    tags_json               TEXT    NOT NULL DEFAULT '[]',
    mode_override           TEXT    CHECK (mode_override IS NULL OR mode_override IN ('ignore', 'observe_only', 'shadow_draft', 'autonomous')),
    external_peer_id        TEXT,
    autonomy_paused         INTEGER NOT NULL DEFAULT 0 CHECK (autonomy_paused IN (0, 1)),
    autonomy_paused_reason  TEXT,
    paused_at               TEXT,
    created_at              TEXT    NOT NULL,
    updated_at              TEXT    NOT NULL
);
