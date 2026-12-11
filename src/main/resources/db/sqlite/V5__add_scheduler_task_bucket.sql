-- New writers persist the bucket. NULL keeps older rows and older writers compatible.
ALTER TABLE ${tablePrefix}scheduler_tasks ADD COLUMN task_bucket INTEGER;

CREATE INDEX ${tablePrefix}scheduler_task_index_by_bucket
  ON ${tablePrefix}scheduler_tasks (owner, status, task_bucket, run_after);

CREATE INDEX ${tablePrefix}scheduler_task_index_by_queue_and_bucket
  ON ${tablePrefix}scheduler_tasks (owner, queue_name, status, task_bucket, run_after);
