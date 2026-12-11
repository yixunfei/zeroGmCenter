-- Run against an authorized MySQL copy at schema V56 or later, with a SELECT-only account.
-- Set @gmweb_inventory_tenant in the same session to a positive signed BIGINT tenant ID.
WITH tenant_input AS (
  SELECT CAST(@gmweb_inventory_tenant AS CHAR) AS raw_id
), requested_tenant AS (
  SELECT CASE
    WHEN CHAR_LENGTH(raw_id) BETWEEN 1 AND 19
      AND LEFT(raw_id, 1) <> '0'
      AND NOT REGEXP_LIKE(raw_id, '[^0-9]')
    THEN CASE
      WHEN CAST(raw_id AS DECIMAL(19, 0)) <= 9223372036854775807
      THEN CAST(raw_id AS SIGNED)
    END
  END AS id
  FROM tenant_input
), inventory AS (
  SELECT
    CASE CAST(j.status AS BINARY)
      WHEN 'PENDING' THEN 'PENDING'
      WHEN 'PENDING_APPROVAL' THEN 'PENDING_APPROVAL'
      WHEN 'RUNNING' THEN 'RUNNING'
      WHEN 'SUCCEEDED' THEN 'SUCCEEDED'
      WHEN 'FAILED' THEN 'FAILED'
      WHEN 'REJECTED' THEN 'REJECTED'
      WHEN 'EXPIRED' THEN 'EXPIRED'
      ELSE 'UNKNOWN'
    END AS job_status,
    CASE CAST(j.approval_state AS BINARY)
      WHEN 'PENDING' THEN 'PENDING'
      WHEN 'NOT_REQUIRED' THEN 'NOT_REQUIRED'
      WHEN 'APPROVED' THEN 'APPROVED'
      WHEN 'REJECTED' THEN 'REJECTED'
      WHEN 'EXPIRED' THEN 'EXPIRED'
      ELSE 'UNKNOWN'
    END AS approval_state,
    CASE
      WHEN j.approval_expired_at IS NOT NULL THEN 'EXPIRY_RECORDED'
      WHEN j.approval_decided_at IS NULL THEN 'DECISION_TIME_MISSING'
      WHEN j.approval_valid_until IS NULL THEN 'NO_RECORDED_DEADLINE'
      WHEN j.approval_valid_until <= CURRENT_TIMESTAMP(6) THEN 'DEADLINE_REACHED'
      ELSE 'DEADLINE_IN_FUTURE'
    END AS approval_times,
    CASE
      WHEN j.artifact_facts_id IS NULL THEN 'ABSENT'
      WHEN f.id IS NOT NULL THEN 'MATCHING_ROW'
      ELSE 'OWNER_MISMATCH'
    END AS artifact_link,
    CASE
      WHEN j.request_key IS NULL AND j.request_hash IS NULL THEN 'UNKEYED'
      WHEN j.request_key IS NULL OR j.request_hash IS NULL THEN 'PARTIAL'
      ELSE 'PRESENT'
    END AS request_anchor
  FROM export_jobs j
  JOIN requested_tenant t ON t.id = j.tenant_id
  LEFT JOIN legacy_export_artifact_facts f
    ON f.id = j.artifact_facts_id
    AND f.tenant_id = j.tenant_id
    AND f.export_job_id = j.id
)
SELECT job_status, approval_state, approval_times, artifact_link, request_anchor, COUNT(*) AS jobs
FROM inventory
GROUP BY job_status, approval_state, approval_times, artifact_link, request_anchor
ORDER BY job_status, approval_state, approval_times, artifact_link, request_anchor;
