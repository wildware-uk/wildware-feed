-- Migration 093 for Postgres, the twin of migrations/093-work-priority.sql: a work card's priority,
-- 1 (urgent) to 4 (low), or NULL for none.
ALTER TABLE "card_work" ADD COLUMN priority bigint CHECK (priority BETWEEN 1 AND 4);
