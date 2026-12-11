package com.gmweb.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import org.hibernate.annotations.JdbcType;

/** Asynchronous export to object storage with approval, watermark and audit (roadmap 4.3/4.8). */
@Entity
@Table(name = "export_jobs")
@Getter @Setter @NoArgsConstructor
public class ExportJob {
  public static final String PENDING = "PENDING";
  public static final String PENDING_APPROVAL = "PENDING_APPROVAL";
  public static final String RUNNING = "RUNNING";
  public static final String SUCCEEDED = "SUCCEEDED";
  public static final String FAILED = "FAILED";
  public static final String REJECTED = "REJECTED";
  public static final String EXPIRED = "EXPIRED";

  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "query_key", nullable = false, length = 160)
  private String queryKey;
  @Column(name = "query_json", length = 8000)
  private String queryJson;
  @Column(nullable = false, length = 10)
  private String format = "CSV";
  @Column(nullable = false, length = 20)
  private String status = PENDING;
  @Column(name = "requested_by", length = 100)
  private String requestedBy;
  @Column(name = "approved_by", length = 100)
  private String approvedBy;
  @Column(name = "approval_state", nullable = false, length = 20)
  private String approvalState = "NOT_REQUIRED";
  @JdbcType(ApprovalInstantJdbcType.class)
  @Column(name = "approval_decided_at")
  private Instant approvalDecidedAt;
  @JdbcType(ApprovalInstantJdbcType.class)
  @Column(name = "approval_valid_until")
  private Instant approvalValidUntil;
  @JdbcType(ApprovalInstantJdbcType.class)
  @Column(name = "approval_expired_at")
  private Instant approvalExpiredAt;
  @Column(name = "row_count", nullable = false)
  private int rowCount;
  @Column(name = "object_key", length = 500)
  private String objectKey;
  @Column(length = 160)
  private String watermark;
  @Column(name = "download_token", length = 160)
  private String downloadToken;
  /**
   * Written by the completion SQL from the database clock, so it is decoded with the physical
   * session's zone like the approval instants; the default mapping would add the session offset.
   */
  @JdbcType(ApprovalInstantJdbcType.class)
  @Column(name = "token_expires_at")
  private Instant tokenExpiresAt;
  @Column(name = "download_count", nullable = false)
  private int downloadCount;
  @Column(name = "failure_reason", length = 1000)
  private String failureReason;
  @Column(name = "request_key", length = 190)
  private String requestKey;
  @Column(name = "request_hash", length = 128)
  private String requestHash;
  /** Set once by the completion transaction; null for every legacy row and never backfilled. */
  @JsonIgnore
  @Column(name = "artifact_facts_id")
  private Long artifactFactsId;
  @JdbcType(ApprovalInstantJdbcType.class)
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
  /** Also written by the completion/failure SQL, so it shares the session-zone decoding. */
  @JdbcType(ApprovalInstantJdbcType.class)
  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt = Instant.now();
}
