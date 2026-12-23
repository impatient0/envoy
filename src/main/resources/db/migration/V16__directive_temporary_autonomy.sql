-- Add directives.temporary_autonomy for mission-scoped temporary autonomy without mutating policy_overrides.mode (ADR 0022 §2).
ALTER TABLE directives ADD COLUMN temporary_autonomy INTEGER NOT NULL DEFAULT 0;
