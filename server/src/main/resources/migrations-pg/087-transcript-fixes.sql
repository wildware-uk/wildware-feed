-- Migration 087 for Postgres, the twin of migrations/087-transcript-fixes.sql: the fix an agent made to
-- a voice note's transcript, with the transcript as first heard.
ALTER TABLE "messages" ADD COLUMN transcript_fix text COLLATE "C";
