-- Migration 083: an agent shares a secret it made with another agent (docs/SECRETS.md "An agent
-- shares its own secret"). shared_by is the agent that added this reader with share_secret; NULL
-- means a person did (in Settings, or by allowing a request). An agent removes only the readers it
-- added itself.
ALTER TABLE secret_agents ADD COLUMN shared_by TEXT;
