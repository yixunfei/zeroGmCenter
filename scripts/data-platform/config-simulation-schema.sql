-- Test-only schema. Run once as an administrator on the designated sandbox instance.
-- No IF NOT EXISTS: an unexpected existing schema must be investigated, not reused.
CREATE DATABASE gmweb_config_sim CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
USE gmweb_config_sim;
CREATE TABLE config_state (
  namespace VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  mark_bytes BLOB NULL,
  semantic_bytes MEDIUMBLOB NULL,
  floors_bytes BLOB NOT NULL,
  history_text TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  version_num BIGINT NOT NULL,
  CHECK ((mark_bytes IS NULL) = (semantic_bytes IS NULL))
) ENGINE=InnoDB;
