-- Migration 090: when each update card last had something happen, so the feed pages
-- cards by their last activity rather than by when they were posted. It is the newest of the card's
-- own time, its last work-state change and its last live reply that isn't a follow line: the rule
-- the apps sort by. The server keeps it current as replies land, are unsent, and as work moves.
ALTER TABLE updates ADD COLUMN activity_at INTEGER NOT NULL DEFAULT 0;

UPDATE updates SET activity_at = max(
	created_at,
	coalesce(status_at, 0),
	coalesce((
		SELECT max(m.created_at) FROM messages AS m
		WHERE m.team_id = updates.team_id AND m.update_id = updates.id AND m.deleted_at IS NULL AND coalesce(m.source, '') <> 'follow'
	), 0)
);

CREATE INDEX updates_activity ON updates (team_id, activity_at DESC, seq DESC) WHERE deleted_at IS NULL;
CREATE INDEX updates_project_activity ON updates (team_id, project_id, activity_at DESC, seq DESC) WHERE deleted_at IS NULL;
