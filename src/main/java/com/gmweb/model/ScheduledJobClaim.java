package com.gmweb.model;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Durable claim ledger row of protocol B: C1 commits CLAIMED, C2 commits RUN_LINKED. */
@Entity
@Table(name = "scheduled_job_claim", uniqueConstraints = @UniqueConstraint(name = "uq_scheduled_claim_idem", columnNames = {"tenant_id", "idempotency_key"}))
@Getter @Setter @NoArgsConstructor
public class ScheduledJobClaim {
  public static final String CLAIMED = "CLAIMED";
  public static final String RUN_LINKED = "RUN_LINKED";
  public static final String MISSED = "MISSED";
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  @Column(name = "tenant_id", nullable = false) private Long tenantId;
  @Column(name = "job_id", nullable = false) private Long jobId;
  @Column(name = "due_at", nullable = false) private Instant dueAt;
  @Column(name = "idempotency_key", nullable = false, length = 190) private String idempotencyKey;
  @Column(nullable = false, length = 16) private String state = CLAIMED;
  @Column(name = "claimed_at", nullable = false) private Instant claimedAt = Instant.now();
  @Column(name = "claim_owner", nullable = false, length = 64) private String claimOwner;
  @Column(name = "run_id") private Long runId;
}
