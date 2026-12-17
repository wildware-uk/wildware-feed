-- Migration 092 for Postgres, the twin of migrations/092-playback-warning.sql: a plain note on a video
-- that Windows or iPhones can't play, with the ffmpeg fix, and when the uploading agent was told.
ALTER TABLE "media" ADD COLUMN playback_warning text COLLATE "C";
ALTER TABLE "media" ADD COLUMN playback_noted_at bigint;
