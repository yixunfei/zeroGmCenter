-- H20-EXPORT-APPROVAL-HTTP-SUMMARY（R3 §3.3、§9 第 2 步）：审批摘要展示投影列。
-- 单列承载受理时一次性写入的 approval-summary-v1 JSON；无索引、无回填、无数据迁移。
-- 旧行保持 NULL 由查询层降级（UNAVAILABLE），本脚本不猜测、不从审计/当前配置重建。
-- 该列是非权威展示投影：不进入 F-1..F-11、不参与指纹/授权/CAS/claim/预算/审计。
-- H2/MySQL 双可执行：每语句单一变更，列定义含显式可空与长度上限。

ALTER TABLE dataset_execution_jobs ADD COLUMN approval_summary_json VARCHAR(4000) NULL;
