-- Migration 089: details on work (docs/WORK_DETAILS.md). A card marked as work can carry a size in
-- story points and a due date (card_work, one row per card), and can depend on other work cards
-- (card_dependencies, one row per link: the card waits on its blocker). Deleting a card wipes its
-- row and every link it is on, at either end. A link's told_at is set once the waiting card's thread
-- has said it is ready, so the same news is not sent twice.
CREATE TABLE card_work (
	seq INTEGER PRIMARY KEY AUTOINCREMENT,
	team_id TEXT NOT NULL DEFAULT 'home',
	card_kind TEXT NOT NULL CHECK (card_kind IN ('update', 'message')),
	card_id TEXT NOT NULL,
	size INTEGER,
	due TEXT,
	updated_by TEXT NOT NULL,
	updated_at INTEGER NOT NULL
) STRICT;

CREATE UNIQUE INDEX card_work_card ON card_work (team_id, card_kind, card_id);

CREATE TABLE card_dependencies (
	seq INTEGER PRIMARY KEY AUTOINCREMENT,
	team_id TEXT NOT NULL DEFAULT 'home',
	card_kind TEXT NOT NULL CHECK (card_kind IN ('update', 'message')),
	card_id TEXT NOT NULL,
	blocker_kind TEXT NOT NULL CHECK (blocker_kind IN ('update', 'message')),
	blocker_id TEXT NOT NULL,
	created_by TEXT NOT NULL,
	created_at INTEGER NOT NULL,
	told_at INTEGER
) STRICT;

CREATE UNIQUE INDEX card_dependencies_pair ON card_dependencies (team_id, card_kind, card_id, blocker_kind, blocker_id);
CREATE INDEX card_dependencies_blocker ON card_dependencies (team_id, blocker_kind, blocker_id);
