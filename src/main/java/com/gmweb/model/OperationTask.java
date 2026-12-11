package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Durable execution record for an operation or declarative command (roadmap 4.4).
 *
 * <p>The row is the source of truth: it carries the command key, the game/environment
 * scope, item counters, the idempotency scope and the lease used to recover a task whose
 * worker died mid-execution.
 */
@Entity @Table(name="operation_tasks") @Getter @Setter @NoArgsConstructor
public class OperationTask {
  public static final String DRAFT = "DRAFT";
  public static final String PREVIEWED = "PREVIEWED";
  public static final String PENDING_APPROVAL = "PENDING_APPROVAL";
  public static final String QUEUED = "QUEUED";
  public static final String RUNNING = "RUNNING";
  public static final String SUCCEEDED = "SUCCEEDED";
  public static final String PARTIAL_FAILED = "PARTIAL_FAILED";
  public static final String FAILED = "FAILED";
  public static final String CANCELLED = "CANCELLED";
  public static final String MANUAL_REVIEW = "MANUAL_REVIEW";

  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; private Long tenantId = 1L;
  @Column(nullable=false) private String operationKind;
  @Column(nullable=false) private String status="PENDING";
  private String idempotencyKey;
  @Column(name="operator_name", length=100) private String operatorName;
  private int targetCount;
  private String operationId;
  @Column(length=2000) private String resultMessage;
  @Column(length=10000) private String requestPayload;
  @Column(name="command_review_summary", columnDefinition="TEXT") private String commandReviewSummary;
  @Column(name="command_key", length=160) private String commandKey;
  @Column(name="executor_kind", length=40) private String executorKind;
  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(name="player_target_digest", length=64, insertable=false, updatable=false) private String playerTargetDigest;
  @Column(name="command_version") private Long commandVersion;
  @Column(name="command_destination_stamp", length=64) private String commandDestinationStamp;
  @Column(name="player_status_receipt_stamp", length=64) private String playerStatusReceiptStamp;
  @Column(name="item_grant_receipt_stamp", length=64) private String itemGrantReceiptStamp;
  private Long itemGrantBatchId;
  private Long itemGrantPreviousTaskId;
  @Column(name="game_id") private Long gameId;
  @Column(name="environment_id") private Long environmentId;
  @Column(name="zone_id") private Long zoneId;
  @Column(name="total_items", nullable=false) private int totalItems;
  @Column(name="failed_items", nullable=false) private int failedItems;
  @Column(name="succeeded_items", nullable=false) private int succeededItems;
  @Column(name="idempotency_scope", length=200) private String idempotencyScope;
  @Column(name="lease_until") private Instant leaseUntil;
  @Column(name="worker_id", length=100) private String workerId;
  @Column(name="attempt_count", nullable=false) private int attemptCount;
  @Column(name="max_attempts", nullable=false) private int maxAttempts = 3;
  @Column(name="next_attempt_at") private Instant nextAttemptAt;
  @Column(name="failure_class", length=30) private String failureClass;
  @Column(name="review_reason", length=500) private String reviewReason;
  private Instant createdAt;
  private Instant updatedAt;

  public String getFailureClass() {
    return currentFailureClass(status, failureClass);
  }

  public static String currentFailureClass(String status, String failureClass) {
    // Previously settled retries can still store the classification from an earlier attempt.
    return SUCCEEDED.equals(status) ? null : failureClass;
  }

  @PrePersist void beforeInsert(){ createdAt=Instant.now(); updatedAt=createdAt; }
  @PreUpdate void beforeUpdate(){ updatedAt=Instant.now(); }
}
