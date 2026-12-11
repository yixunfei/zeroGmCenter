package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * H08 D04: durable marker behind the atomic first-occurrence decision of a bounded one-shot run
 * alarm. The unique key (tenant_id, run_id, action) is the linearization point: exactly one
 * concurrent decider inserts the marker, and an event of another run — even one whose id merely
 * contains this run's id — can never satisfy or suppress this run's claim.
 */
@Entity
@Table(name = "scheduled_run_once_events")
@Getter @Setter @NoArgsConstructor
public class ScheduledRunOnceEvent {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "run_id", nullable = false)
  private Long runId;
  @Column(nullable = false, length = 80)
  private String action;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
