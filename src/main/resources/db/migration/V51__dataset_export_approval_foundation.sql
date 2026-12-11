-- H20-EXPORT-APPROVAL-PERSISTENCE-FOUNDATION（R5 §6 迁移窗口、§10.2 列及模型）。
-- 运维窗口前置（脚本外执行）：禁止新受理或明确保守拒绝；真实停止 worker 进程或等价隔离并处理在途。
-- 本脚本先断言 RUNNING=0，非零即整体失败中止迁移；随后加列、存量分治、补索引。
-- 历史终态仅标 NOT_REQUIRED（历史、不重领）；指纹/规则版本/预算/批准人/时间/期限等授权事实保持 NULL。
-- 本脚本不含 P-1..P-7 任何生产阈值、TTL、角色名单或默认批准状态。

-- 1) RUNNING=0 门禁：存量 RUNNING 非零时 CHECK 冲突，迁移整体失败中止。
DROP TABLE IF EXISTS migration_gate_running_zero;
CREATE TABLE migration_gate_running_zero (
  running_count BIGINT NOT NULL,
  CONSTRAINT chk_migration_gate_running_zero CHECK (running_count = 0)
);
INSERT INTO migration_gate_running_zero
SELECT COUNT(*) FROM dataset_execution_jobs WHERE status = 'RUNNING';
DROP TABLE migration_gate_running_zero;

-- 2) 审批持久化基础列，全部可空；历史行保留 NULL，不补造授权事实。
-- H2/MySQL 双可执行：每语句单一变更。
ALTER TABLE dataset_execution_jobs ADD COLUMN approval_state VARCHAR(20);
ALTER TABLE dataset_execution_jobs ADD COLUMN approval_fingerprint VARCHAR(64);
ALTER TABLE dataset_execution_jobs ADD COLUMN approval_rules_version VARCHAR(64);
ALTER TABLE dataset_execution_jobs ADD COLUMN allowed_max_rows BIGINT;
ALTER TABLE dataset_execution_jobs ADD COLUMN allowed_max_bytes BIGINT;
ALTER TABLE dataset_execution_jobs ADD COLUMN format VARCHAR(20);
ALTER TABLE dataset_execution_jobs ADD COLUMN pending_expires_at TIMESTAMP;
ALTER TABLE dataset_execution_jobs ADD COLUMN approved_by VARCHAR(100);
ALTER TABLE dataset_execution_jobs ADD COLUMN approved_at TIMESTAMP;
ALTER TABLE dataset_execution_jobs ADD COLUMN approval_valid_until TIMESTAMP;
ALTER TABLE dataset_execution_jobs ADD CONSTRAINT chk_dataset_job_approval_state
  CHECK (approval_state IS NULL OR approval_state IN ('NOT_REQUIRED', 'PENDING', 'APPROVED', 'REJECTED'));
ALTER TABLE dataset_execution_jobs ADD CONSTRAINT chk_dataset_job_approval_fingerprint
  CHECK (approval_fingerprint IS NULL
         OR (CHAR_LENGTH(approval_fingerprint) = 64
             AND CAST(approval_fingerprint AS BINARY) = CAST(LOWER(approval_fingerprint) AS BINARY)
             AND REGEXP_LIKE(approval_fingerprint, '^[0-9a-f]{64}$')));
-- 大小写说明：MySQL 默认非二进制排序规则下 REGEXP_LIKE 大小写不敏感（会接受含大写 A-F 的值），
-- 故先用二进制字节比较强制 approval_fingerprint 与其 LOWER 相等（真实大小写敏感，非字符串替换、
-- 非测试归一化）；H2 REGEXP 本身大小写敏感，该比较在两库语义一致。非法字符/空白/长度由
-- REGEXP_LIKE 与 CHAR_LENGTH 继续拒绝；NULL 与合法 64 位小写 hex 通过。

-- 3) 存量分治：QUEUED 一律 FAILED 并要求重新创建导出；不补造授权。
UPDATE dataset_execution_jobs
SET status = 'FAILED',
    failure = '审批准入变更，请重新创建导出',
    finished_at = CURRENT_TIMESTAMP,
    lease_token = NULL,
    lease_until = NULL
WHERE status = 'QUEUED';

-- 4) 历史终态（含上一步失败的旧 QUEUED）仅作历史标记 NOT_REQUIRED，永不重领、不要求补批。
UPDATE dataset_execution_jobs
SET approval_state = 'NOT_REQUIRED'
WHERE status IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'EXPIRED');

-- 5) 候选与待决期限检索索引（R5 §10.2 实现期方案）。
CREATE INDEX idx_dataset_job_approval
  ON dataset_execution_jobs (status, approval_state, approval_valid_until);
CREATE INDEX idx_dataset_job_approval_pending
  ON dataset_execution_jobs (approval_state, pending_expires_at);
