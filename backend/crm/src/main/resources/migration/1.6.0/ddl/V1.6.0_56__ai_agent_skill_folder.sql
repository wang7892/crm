-- A null folder identifies existing database-only skills awaiting their first export.
ALTER TABLE ai_agent_query_knowledge ADD COLUMN skill_folder VARCHAR(128) DEFAULT NULL;
