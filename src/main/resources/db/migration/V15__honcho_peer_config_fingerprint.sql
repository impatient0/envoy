-- Store durable Honcho 3-peer session observation config fingerprint to prevent restart bootstrap storms (ADR 0022 §3).
ALTER TABLE honcho_watermarks ADD COLUMN peer_config_fingerprint TEXT;
