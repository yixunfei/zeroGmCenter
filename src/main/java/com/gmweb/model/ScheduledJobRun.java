package com.gmweb.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.Set;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "scheduled_job_runs", uniqueConstraints = @UniqueConstraint(name = "uq_scheduled_run_idem", columnNames = {"tenant_id", "idempotency_key"}))
@Getter @Setter @NoArgsConstructor
public class ScheduledJobRun {
  public static final String QUEUED = "QUEUED";
  public static final String RUNNING = "RUNNING";
  public static final String SUBMITTING = "SUBMITTING";
  public static final String SUBMITTED = "SUBMITTED";
  public static final String CANCELLING = "CANCELLING";
  public static final String SUCCEEDED = "SUCCEEDED";
  public static final String FAILED = "FAILED";
  public static final String UNKNOWN = "UNKNOWN";
  public static final String CANCELLED = "CANCELLED";
  public static final String CANCELLED_WITH_CHILD = "CANCELLED_WITH_CHILD";
  public static final Set<String> TERMINAL =
      Set.of(SUCCEEDED, FAILED, UNKNOWN, CANCELLED, CANCELLED_WITH_CHILD);
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  @Column(name = "tenant_id", nullable = false) private Long tenantId;
  @Column(name = "job_id", nullable = false) private Long jobId;
  @Column(nullable = false, length = 30) private String status = QUEUED;
  @Column(name = "idempotency_key", nullable = false, length = 240) private String idempotencyKey;
  @Column(name = "attempt_count", nullable = false) private int attemptCount;
  @Column(name = "next_attempt_at") private Instant nextAttemptAt;
  @Column(name = "error_summary", length = 1000) private String errorSummary;
  @Column(name = "started_at") private Instant startedAt;
  @Column(name = "finished_at") private Instant finishedAt;
  @Column(name = "triggered_by", length = 100) private String triggeredBy;
  @Column(name = "payload_json", length = 10000) private String payloadJson;
  @Column(name = "fencing_token", nullable = false) private long fencingToken = 1L;
  @Column(name = "owner_id", length = 64) private String ownerId;
  @Column(name = "lease_until") private Instant leaseUntil;
  @Column(name = "cancel_requested", length = 200) private String cancelRequested;
  @Column(name = "cancelling", length = 200) private String cancelling;
  @Column(name = "submit_started_at") private Instant submitStartedAt;
  @Column(name = "related_entity_type", length = 30) private String relatedEntityType;
  @Column(name = "related_entity_id") private Long relatedEntityId;
  @Column(name = "result_summary", length = 1000) private String resultSummary;
  @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();
}
