-- Migration 091: teammates. A lead agent registers short-lived helper agents ("teammates") that
-- connect under their own name. A teammate is an ordinary agents row with a parent: it sees what its
-- lead sees (optionally fewer channels), follows only its own threads, and its token dies when it is
-- released, sits idle past its limit, or its lead is revoked. Its token is handed over once, through
-- a short-lived claim code, so it never has to pass through the lead's own context.
ALTER TABLE agents ADD COLUMN parent_agent_id TEXT;
ALTER TABLE agents ADD COLUMN idle_limit_ms INTEGER;
ALTER TABLE agents ADD COLUMN teammate_channels TEXT;
ALTER TABLE agents ADD COLUMN claim_hash TEXT;
ALTER TABLE agents ADD COLUMN claim_expires_at INTEGER;

CREATE INDEX agents_parent ON agents (team_id, parent_agent_id) WHERE parent_agent_id IS NOT NULL;
CREATE INDEX agents_claim ON agents (team_id, claim_hash) WHERE claim_hash IS NOT NULL;
-- One live teammate per name in a team, so two registers of one name at once can't both get in.
CREATE UNIQUE INDEX agents_teammate_name ON agents (team_id, lower(name)) WHERE parent_agent_id IS NOT NULL AND revoked_at IS NULL;
