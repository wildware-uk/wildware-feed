-- Migration 085: large files that go straight to the bucket in parts (docs/HOSTING.md, "Large
-- uploads"). A row is one S3 multipart upload: the media row it fills (made when the upload starts,
-- so the declared size counts against the team's storage at once), the bucket's upload id and key,
-- and the part size the uploader was given. expires_at moves on while the uploader keeps asking
-- for part links; an open upload past it is aborted by the sweeper, its parts and media row with
-- it. completed_at is set once the parts were joined; the row then stays a day, so a repeated
-- "complete" gets the same answer, and is swept.
CREATE TABLE multipart_uploads (
	seq INTEGER PRIMARY KEY AUTOINCREMENT,
	team_id TEXT NOT NULL DEFAULT 'home',
	id TEXT NOT NULL UNIQUE,
	media_id TEXT NOT NULL UNIQUE,
	upload_id TEXT NOT NULL,
	object_key TEXT NOT NULL,
	part_size INTEGER NOT NULL,
	part_count INTEGER NOT NULL,
	bytes INTEGER NOT NULL,
	created_at INTEGER NOT NULL,
	expires_at INTEGER NOT NULL,
	completed_at INTEGER
) STRICT;

CREATE INDEX multipart_uploads_expires ON multipart_uploads (team_id, expires_at);
