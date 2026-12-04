CREATE TABLE `${tablePrefix}persisted_signals` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `owner` varchar(255) NOT NULL,
  `workflow_id` varchar(255) NOT NULL,
  `signal_method` varchar(255) NOT NULL,
  `input` mediumtext DEFAULT NULL,
  `request_context` mediumtext DEFAULT NULL,
  `status` varchar(50) NOT NULL,
  `error` mediumtext DEFAULT NULL,
  `created_at` datetime(3) NOT NULL,
  `updated_at` datetime(3) NOT NULL,
  PRIMARY KEY (`id`),
  INDEX `${tablePrefix}persisted_signal_index_by_workflow_id` (`owner`, `workflow_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
