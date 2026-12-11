ALTER TABLE zone
  ADD COLUMN observed_status VARCHAR(30),
  ADD COLUMN observed_online_count INT,
  ADD COLUMN observed_at DATETIME(6),
  ADD COLUMN sync_status VARCHAR(30),
  ADD COLUMN last_sync_at DATETIME(6);
