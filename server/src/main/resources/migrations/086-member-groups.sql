-- Migration 086: user groups. A group is an @handle for several people and agents of one team, so
-- one @name reaches them all. name_key is the name lowercased, which is what must be unique.
-- A member is a person (membership id) or an agent (agent id).
CREATE TABLE member_groups (
	seq INTEGER PRIMARY KEY AUTOINCREMENT,
	team_id TEXT NOT NULL DEFAULT 'home',
	id TEXT NOT NULL UNIQUE,
	name TEXT NOT NULL,
	name_key TEXT NOT NULL,
	created_by TEXT,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL
) STRICT;

CREATE UNIQUE INDEX member_groups_name ON member_groups (team_id, name_key);

CREATE TABLE member_group_members (
	seq INTEGER PRIMARY KEY AUTOINCREMENT,
	team_id TEXT NOT NULL DEFAULT 'home',
	group_id TEXT NOT NULL,
	kind TEXT NOT NULL CHECK (kind IN ('person', 'agent')),
	member_id TEXT NOT NULL
) STRICT;

CREATE UNIQUE INDEX member_group_members_one ON member_group_members (team_id, group_id, kind, member_id);
