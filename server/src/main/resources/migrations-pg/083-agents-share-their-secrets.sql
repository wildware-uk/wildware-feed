-- Migration 083 for Postgres, the twin of migrations/083-agents-share-their-secrets.sql: which agent
-- added this reader to the secret with share_secret (NULL: a person did).
ALTER TABLE "secret_agents" ADD COLUMN shared_by text COLLATE "C";
