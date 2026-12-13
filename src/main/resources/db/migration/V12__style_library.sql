-- Reusable, person-neutral Style Profile Library (ADR 0017 §1).

CREATE TABLE style_library_profiles (
    slug             TEXT PRIMARY KEY,
    name             TEXT NOT NULL,
    description      TEXT NOT NULL DEFAULT '',
    curated_json     TEXT NOT NULL,
    metrics_json     TEXT,
    pragmatics_json  TEXT,
    source_meta_json TEXT,
    curated_model    TEXT,
    created_at       TEXT NOT NULL,
    updated_at       TEXT NOT NULL
);
