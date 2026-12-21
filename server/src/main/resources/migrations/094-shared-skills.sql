-- The team's shared skills (spec/18): one library per team, and the newest 50 versions of each.
-- A deleted skill keeps its row, without its text or versions; its name is then free.
CREATE TABLE skills (
	seq INTEGER PRIMARY KEY AUTOINCREMENT,
	team_id TEXT NOT NULL DEFAULT 'home',
	id TEXT NOT NULL UNIQUE,
	name TEXT NOT NULL,
	description TEXT NOT NULL,
	version INTEGER NOT NULL,
	enabled INTEGER NOT NULL,
	digest TEXT NOT NULL,
	file_count INTEGER NOT NULL,
	created_by TEXT NOT NULL,
	created_at INTEGER NOT NULL,
	updated_by TEXT NOT NULL,
	updated_at INTEGER NOT NULL,
	deleted_at INTEGER
) STRICT;

CREATE UNIQUE INDEX skills_name ON skills (team_id, name) WHERE deleted_at IS NULL;

CREATE TABLE skill_versions (
	seq INTEGER PRIMARY KEY AUTOINCREMENT,
	team_id TEXT NOT NULL DEFAULT 'home',
	id TEXT NOT NULL UNIQUE,
	skill_id TEXT NOT NULL,
	version INTEGER NOT NULL,
	description TEXT NOT NULL,
	files TEXT NOT NULL,
	file_count INTEGER NOT NULL,
	note TEXT,
	digest TEXT NOT NULL,
	saved_by TEXT NOT NULL,
	saved_at INTEGER NOT NULL,
	restored_from INTEGER
) STRICT;

CREATE UNIQUE INDEX skill_versions_skill ON skill_versions (team_id, skill_id, version);
