-- Migration 084: a live status on a thread (docs/THREAD_STATUS.md). Each agent keeps at most one
-- short line on each thread, saying what it is doing, why it is blocked or what it waits on, and
-- rewrites it as it goes instead of posting comments. The thread is named by its root: an update, a
-- question (request) or a feed post (message). project_id is the thread's channel, so a read can
-- leave out the channels a person can't see. state is working, blocked, waiting or done; text is at
-- most 280 characters of markdown. Clearing a status deletes its row.
CREATE TABLE thread_statuses (
	seq INTEGER PRIMARY KEY AUTOINCREMENT,
	team_id TEXT NOT NULL DEFAULT 'home',
	id TEXT NOT NULL UNIQUE,
	thread_kind TEXT NOT NULL CHECK (thread_kind IN ('update', 'message', 'request')),
	thread_id TEXT NOT NULL,
	project_id TEXT,
	agent_id TEXT NOT NULL,
	state TEXT NOT NULL CHECK (state IN ('working', 'blocked', 'waiting', 'done')),
	text TEXT NOT NULL,
	created_at INTEGER NOT NULL,
	updated_at INTEGER NOT NULL
) STRICT;

CREATE UNIQUE INDEX thread_statuses_one ON thread_statuses (team_id, thread_kind, thread_id, agent_id);
CREATE INDEX thread_statuses_recent ON thread_statuses (team_id, updated_at);
