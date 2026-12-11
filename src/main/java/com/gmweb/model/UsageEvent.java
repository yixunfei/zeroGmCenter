package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A metered usage record for billing and reconciliation (roadmap 4.10). */
@Entity
@Table(name = "usage_events", indexes = @Index(name = "idx_usage_event_tenant", columnList = "tenant_id,usage_key,recorded_at"))
@Getter @Setter @NoArgsConstructor
public class UsageEvent {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "usage_key", nullable = false, length = 60)
  private String usageKey;
  @Column(nullable = false)
  private long quantity = 1;
  @Column(name = "game_id")
  private Long gameId;
  @Column(name = "environment_id")
  private Long environmentId;
  @Column(length = 200)
  private String reference;
  @Column(length = 100)
  private String actor;
  @Column(name = "recorded_at", nullable = false)
  private Instant recordedAt = Instant.now();
  @Column(nullable = false)
  private boolean billed;
}
