-- Persisted ordered favorite contacts for the Admin Dashboard Contacts view.
-- Stored separately from chat_settings so starring an unconfigured contact never mutates its configured/policy state.

CREATE TABLE admin_contact_favorites (
    chat_id     INTEGER PRIMARY KEY,
    position    INTEGER NOT NULL,
    updated_at  TEXT    NOT NULL
);

CREATE INDEX idx_admin_contact_favorites_position ON admin_contact_favorites (position);
