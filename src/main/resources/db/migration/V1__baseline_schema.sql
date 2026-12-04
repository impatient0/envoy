-- Envoy operational state schema (ADR 0002, ADR 0003, ADR 0004).
-- Zero duplicate Telegram message mirror tables: tg-cadence owns messages.db.

CREATE TABLE honcho_watermarks (
    chat_id             INTEGER PRIMARY KEY,
    honcho_peer_id      TEXT    NOT NULL,
    honcho_session_id   TEXT    NOT NULL,
    last_synced_msg_id  INTEGER NOT NULL DEFAULT 0,
    last_synced_at      TEXT    NOT NULL,
    updated_at          TEXT    NOT NULL
);

CREATE TABLE media_artifacts (
    chat_id         INTEGER NOT NULL,
    msg_id          INTEGER NOT NULL,
    media_type      TEXT    NOT NULL,
    mime_type       TEXT,
    size_bytes      INTEGER,
    duration_sec    REAL,
    transcript      TEXT,
    tone_note       TEXT,
    summary_text    TEXT,
    extracted_text  TEXT,
    provider        TEXT,
    created_at      TEXT    NOT NULL,
    updated_at      TEXT    NOT NULL,
    PRIMARY KEY (chat_id, msg_id)
);

CREATE TABLE surfaced_aborts (
    job_id       TEXT    PRIMARY KEY,
    chat_id      INTEGER NOT NULL,
    surfaced_at  TEXT    NOT NULL
);

CREATE INDEX idx_surfaced_aborts_chat_id ON surfaced_aborts (chat_id);

CREATE TABLE scheduled_wakes (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    chat_id              INTEGER NOT NULL,
    reason               TEXT    NOT NULL,
    wake_at              TEXT    NOT NULL,
    status               TEXT    NOT NULL DEFAULT 'pending',
    urgency              TEXT    NOT NULL DEFAULT 'normal',
    cached_dialog_token  TEXT,
    token_expires_at     TEXT,
    payload_json         TEXT,
    created_at           TEXT    NOT NULL,
    updated_at           TEXT    NOT NULL
);

CREATE INDEX idx_scheduled_wakes_due ON scheduled_wakes (status, wake_at);
CREATE INDEX idx_scheduled_wakes_chat_status ON scheduled_wakes (chat_id, status);

CREATE TABLE shadow_drafts (
    draft_id        TEXT    PRIMARY KEY,
    chat_id         INTEGER NOT NULL,
    bubbles_json    TEXT    NOT NULL,
    notes           TEXT,
    status          TEXT    NOT NULL DEFAULT 'pending',
    trigger_msg_id  INTEGER,
    created_at      TEXT    NOT NULL,
    resolved_at     TEXT
);

CREATE INDEX idx_shadow_drafts_chat_status ON shadow_drafts (chat_id, status);

CREATE TABLE missions (
    mission_id      TEXT PRIMARY KEY,
    objective       TEXT NOT NULL,
    context_notes   TEXT,
    status          TEXT NOT NULL DEFAULT 'active',
    deadline_at     TEXT,
    report_summary  TEXT,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL,
    completed_at    TEXT
);

CREATE INDEX idx_missions_status ON missions (status);

CREATE TABLE directives (
    directive_id     TEXT    PRIMARY KEY,
    mission_id       TEXT    REFERENCES missions (mission_id) ON DELETE CASCADE,
    chat_id          INTEGER NOT NULL,
    instruction      TEXT    NOT NULL,
    status           TEXT    NOT NULL DEFAULT 'active',
    outcome_summary  TEXT,
    deadline_at      TEXT,
    created_at       TEXT    NOT NULL,
    updated_at       TEXT    NOT NULL,
    resolved_at      TEXT
);

CREATE INDEX idx_directives_chat_status ON directives (chat_id, status);
CREATE INDEX idx_directives_mission_id ON directives (mission_id);

CREATE TABLE turn_telemetry (
    id                           INTEGER PRIMARY KEY AUTOINCREMENT,
    chat_id                      INTEGER NOT NULL,
    session_key                  TEXT    NOT NULL,
    policy_profile               TEXT    NOT NULL,
    model                        TEXT    NOT NULL,
    cache_ttl                    TEXT,
    terminal_action              TEXT    NOT NULL,
    input_tokens                 INTEGER NOT NULL DEFAULT 0,
    output_tokens                INTEGER NOT NULL DEFAULT 0,
    cache_creation_input_tokens  INTEGER NOT NULL DEFAULT 0,
    cache_read_input_tokens      INTEGER NOT NULL DEFAULT 0,
    cost_rub                     REAL,
    latency_ms                   INTEGER NOT NULL DEFAULT 0,
    created_at                   TEXT    NOT NULL
);

CREATE INDEX idx_turn_telemetry_chat_created ON turn_telemetry (chat_id, created_at);
CREATE INDEX idx_turn_telemetry_created ON turn_telemetry (created_at);
