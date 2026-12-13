-- Keyed global non-policy configuration overrides (ADR 0019 §1).

CREATE TABLE config_overrides (
    config_key  TEXT PRIMARY KEY,
    value_text  TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    updated_by  TEXT NOT NULL
);
