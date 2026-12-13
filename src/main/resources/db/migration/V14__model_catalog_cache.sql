CREATE TABLE llm_model_catalog_providers (
    provider_name  TEXT PRIMARY KEY,
    preset         TEXT NOT NULL,
    status         TEXT NOT NULL,
    model_count    INTEGER NOT NULL DEFAULT 0,
    fetched_at     TEXT,
    error_message  TEXT
);

CREATE TABLE llm_model_catalog_entries (
    provider_name                TEXT NOT NULL,
    model_id                     TEXT NOT NULL,
    display_name                 TEXT,
    context_length               INTEGER,
    input_modalities_json        TEXT,
    output_modalities_json       TEXT,
    prompt_price_per_million     REAL,
    completion_price_per_million REAL,
    updated_at                   TEXT NOT NULL,
    PRIMARY KEY (provider_name, model_id)
);

CREATE INDEX idx_llm_model_catalog_provider ON llm_model_catalog_entries (provider_name);
