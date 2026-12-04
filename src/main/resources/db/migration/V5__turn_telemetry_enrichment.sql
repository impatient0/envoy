-- Enrich turn_telemetry with USD cost, reasoning tokens, tool rounds, and focus/pacing fields (ADR 0003 §2).

ALTER TABLE turn_telemetry ADD COLUMN cost_usd REAL;
ALTER TABLE turn_telemetry ADD COLUMN reasoning_tokens INTEGER NOT NULL DEFAULT 0;
ALTER TABLE turn_telemetry ADD COLUMN tool_rounds INTEGER NOT NULL DEFAULT 0;
ALTER TABLE turn_telemetry ADD COLUMN focus_after REAL;
ALTER TABLE turn_telemetry ADD COLUMN hold_in_chat_sec REAL;
ALTER TABLE turn_telemetry ADD COLUMN pacing_dwell TEXT;
ALTER TABLE turn_telemetry ADD COLUMN pacing_patience REAL;
ALTER TABLE turn_telemetry ADD COLUMN pacing_llm_classified BOOLEAN;
