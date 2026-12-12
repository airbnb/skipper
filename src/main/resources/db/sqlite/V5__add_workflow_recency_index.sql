-- Serve admin workflow search in page order. The trailing status lets SQLite
-- filter status before reading the full workflow row.
CREATE INDEX IF NOT EXISTS ${tablePrefix}workflow_instance_index_by_recency
  ON ${tablePrefix}workflow_instances (owner, created_at, workflow_id, status);
