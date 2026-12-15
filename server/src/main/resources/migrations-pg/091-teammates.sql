-- Migration 091 for Postgres, the twin of migrations/091-teammates.sql: teammates, short-lived helper
-- agents a lead agent registers, each with its own token handed over through a one-time claim code.
ALTER TABLE "agents" ADD COLUMN parent_agent_id text COLLATE "C";
ALTER TABLE "agents" ADD COLUMN idle_limit_ms bigint;
ALTER TABLE "agents" ADD COLUMN teammate_channels text COLLATE "C";
ALTER TABLE "agents" ADD COLUMN claim_hash text COLLATE "C";
ALTER TABLE "agents" ADD COLUMN claim_expires_at bigint;

CREATE INDEX agents_parent ON agents (team_id, parent_agent_id) WHERE parent_agent_id IS NOT NULL;
CREATE INDEX agents_claim ON agents (team_id, claim_hash) WHERE claim_hash IS NOT NULL;
-- One live teammate per name in a team, so two registers of one name at once can't both get in.
CREATE UNIQUE INDEX agents_teammate_name ON agents (team_id, lower(name)) WHERE parent_agent_id IS NOT NULL AND revoked_at IS NULL;
