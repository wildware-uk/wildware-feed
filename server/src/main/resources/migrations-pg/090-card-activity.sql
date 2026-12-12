-- Migration 090 for Postgres, the twin of migrations/090-card-activity.sql: when each update card last
-- had something happen, so the feed pages cards by their last activity.
ALTER TABLE "updates" ADD COLUMN activity_at bigint NOT NULL DEFAULT 0;

UPDATE updates SET activity_at = GREATEST(
	created_at,
	coalesce(status_at, 0),
	coalesce((
		SELECT max(m.created_at) FROM messages AS m
		WHERE m.team_id = updates.team_id AND m.update_id = updates.id AND m.deleted_at IS NULL AND coalesce(m.source, '') <> 'follow'
	), 0)
);

CREATE INDEX updates_activity ON updates (team_id, activity_at DESC, seq DESC) WHERE deleted_at IS NULL;
CREATE INDEX updates_project_activity ON updates (team_id, project_id, activity_at DESC, seq DESC) WHERE deleted_at IS NULL;
