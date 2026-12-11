-- Store ordered executed write actions per turn for multi-tool write batching (ADR 0016 §4).

ALTER TABLE turn_telemetry ADD COLUMN executed_actions_json TEXT;
