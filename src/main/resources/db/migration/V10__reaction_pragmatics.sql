-- Add per-chat curated owner reaction pragmatics column to chat_pragmatics_profiles (ADR 0015 §2).
ALTER TABLE chat_pragmatics_profiles ADD COLUMN reactions_json TEXT;
