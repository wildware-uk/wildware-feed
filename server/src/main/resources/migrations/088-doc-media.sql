-- Migration 088: pictures, videos and files a doc shows (docs/DOC_MEDIA.md). A doc's text names
-- media as `![caption](media:<id>)` or `[name](media:<id>)`; each kept version of the doc records
-- the media its text names here, one row per version and media. Media named by any kept version is
-- never swept, so restoring an old version still shows it. Deleting a doc drops its rows.
CREATE TABLE doc_media (
	seq INTEGER PRIMARY KEY AUTOINCREMENT,
	team_id TEXT NOT NULL DEFAULT 'home',
	doc_id TEXT NOT NULL,
	version INTEGER NOT NULL,
	media_id TEXT NOT NULL
) STRICT;

CREATE UNIQUE INDEX doc_media_pair ON doc_media (team_id, doc_id, version, media_id);
CREATE INDEX doc_media_media ON doc_media (team_id, media_id);
