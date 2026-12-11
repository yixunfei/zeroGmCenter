ALTER TABLE page_attachments DROP CONSTRAINT fk_page_attachment_owner;

CREATE TABLE command_task_attachments (
  task_id BIGINT NOT NULL,
  field_name VARCHAR(100) NOT NULL,
  attachment_id VARCHAR(36),
  owner_id BIGINT NOT NULL,
  filename VARCHAR(200) NOT NULL,
  bytes_count INT NOT NULL,
  sha256 VARCHAR(64) NOT NULL,
  PRIMARY KEY (task_id, field_name),
  CONSTRAINT fk_command_attachment_task FOREIGN KEY (task_id) REFERENCES operation_tasks(id) ON DELETE CASCADE,
  CONSTRAINT fk_command_attachment_file FOREIGN KEY (attachment_id) REFERENCES page_attachments(id) ON DELETE SET NULL
);
CREATE INDEX idx_command_attachment_file ON command_task_attachments(attachment_id);
