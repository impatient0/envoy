-- Global cross-chat sticker visual description cache and decoupled per-chat sticker/emoji pragmatics profiles (ADR 0013 §2).

CREATE TABLE sticker_visual_cache (
    sticker_id        TEXT    PRIMARY KEY,
    sticker_set_name  TEXT,
    sticker_emoji     TEXT,
    animated          INTEGER NOT NULL DEFAULT 0 CHECK (animated IN (0, 1)),
    visual_summary    TEXT    NOT NULL,
    vision_model      TEXT,
    created_at        TEXT    NOT NULL,
    updated_at        TEXT    NOT NULL
);

CREATE TABLE chat_pragmatics_profiles (
    chat_id               INTEGER PRIMARY KEY,
    stickers_json         TEXT,
    emojis_json           TEXT,
    status                TEXT    NOT NULL CHECK (status IN ('ready', 'refreshing', 'failed')),
    source_sample_msgs    INTEGER NOT NULL DEFAULT 0,
    source_latest_msg_id  INTEGER,
    curated_model         TEXT,
    curated_at            TEXT,
    pinned                INTEGER NOT NULL DEFAULT 0 CHECK (pinned IN (0, 1)),
    updated_at            TEXT    NOT NULL
);

CREATE INDEX idx_chat_pragmatics_profiles_status ON chat_pragmatics_profiles (status);
