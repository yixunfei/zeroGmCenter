package com.gmweb.queryexecution;

import com.gmweb.queryexecution.approval.ApprovalState;
import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity
@Table(name = "dataset_execution_jobs")
@Getter
@Setter
@NoArgsConstructor
public class DatasetJob {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false)
  private Long tenantId;

  @Column(nullable = false)
  private Long gameId;

  @Column(nullable = false, length = 100)
  private String owner;

  @Column(nullable = false)
  private Long questionId;

  @Column(nullable = false)
  private long questionVersion;

  @Column(nullable = false)
  private boolean retainedQuestionRevision;

  @Column(nullable = false, length = 160)
  private String name;

  private Long scheduleId;

  @Column(nullable = false, length = 100)
  private String requestKey;

  @Column(nullable = false, columnDefinition = "TEXT")
  private String specJson;

  @Column(nullable = false, length = 64)
  private String policyStamp;

  @Column(nullable = false, length = 20)
  private String status = "QUEUED";

  @Column(length = 40)
  private String leaseToken;

  private Instant leaseUntil;

  @Column(nullable = false)
  private int attempts;

  @Column(nullable = false)
  private long rowCount;

  @Column(nullable = false)
  private long byteCount;

  @Column(length = 10)
  private String quotaDay;

  @Column(nullable = false)
  private boolean quotaTracked;

  @Column(length = 160)
  private String artifactKey;

  @Column(length = 500)
  private String failure;

  @Column(length = 500)
  private String consistency;

  private Instant expiresAt;

  @Column(nullable = false)
  private Instant createdAt = Instant.now();

  private Instant startedAt;
  private Instant finishedAt;

  // 审批持久化基础字段（R5 §10.2）。全部可空：历史行保留 NULL，不补造授权事实；
  // 新行的受理事实由后续受理服务显式写入，本实体不设任何默认值。

  @Enumerated(EnumType.STRING)
  @Column(length = 20)
  private ApprovalState approvalState;

  /** 完整 64 位小写 hex 审批指纹；非审计展示摘要。 */
  @Column(length = 64)
  private String approvalFingerprint;

  @Column(length = 64)
  private String approvalRulesVersion;

  private Long allowedMaxRows;

  private Long allowedMaxBytes;

  /**
   * 行内原始导出格式。列是 VARCHAR(20) 且无值域约束，故按字符串无损映射：未知历史值不得因
   * JPA 枚举转换在读取时失败或被降为空。可执行性解析属于读取/展示层，不改写本列。
   */
  @Column(length = 20)
  private String format;

  private Instant pendingExpiresAt;

  @Column(length = 100)
  private String approvedBy;

  private Instant approvedAt;

  private Instant approvalValidUntil;

  /**
   * 审批摘要展示投影（严格 {@code approval-summary-v1} JSON；R3 §3.3）。可空：
   * V52 前的历史行保持 NULL，不回填；不进入审批指纹快照、不参与授权/CAS/claim/预算/审计，
   * 也不作为第二指纹。内容只由受理事务内的 codec 写入，读取侧的降级属后续查询切片。
   */
  @Column(length = 4000)
  private String approvalSummaryJson;
}
