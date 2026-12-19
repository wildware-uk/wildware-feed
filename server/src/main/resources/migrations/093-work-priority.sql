-- Migration 093: a priority on work (docs/WORK_DETAILS.md), beside size and due. 1 is urgent, 2 high,
-- 3 medium and 4 low; NULL is none. The API and the tools say the words.
ALTER TABLE card_work ADD COLUMN priority INTEGER CHECK (priority BETWEEN 1 AND 4);
