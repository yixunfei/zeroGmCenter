CREATE TABLE dataset_documentation (
  dataset_id BIGINT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  document_json TEXT NOT NULL,
  version BIGINT NOT NULL,
  CONSTRAINT fk_dataset_documentation_dataset FOREIGN KEY (dataset_id)
    REFERENCES logical_datasets(id) ON DELETE CASCADE
);
