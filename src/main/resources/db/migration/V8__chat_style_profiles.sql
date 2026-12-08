-- Persisted async LLM-curated per-chat style profiles and deterministic metrics (ADR 0012 §3.1).

CREATE TABLE chat_style_profiles (
    chat_id               INTEGER PRIMARY KEY,
    curated_json          TEXT,
    metrics_json          TEXT,
    status                TEXT    NOT NULL CHECK (status IN ('ready', 'refreshing', 'failed')),
    source_sample_turns   INTEGER NOT NULL DEFAULT 0,
    source_latest_msg_id  INTEGER,
    curated_model         TEXT,
    curated_at            TEXT,
    pinned                INTEGER NOT NULL DEFAULT 0 CHECK (pinned IN (0, 1)),
    updated_at            TEXT    NOT NULL
);

CREATE INDEX idx_chat_style_profiles_status ON chat_style_profiles (status);
