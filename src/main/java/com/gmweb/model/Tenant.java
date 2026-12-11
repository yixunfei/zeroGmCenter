package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.Instant;

@Entity
@Table(name = "tenants")
@Getter @Setter @NoArgsConstructor
public class Tenant {
  public static final String STATE_ACTIVE = "ACTIVE";
  public static final String STATE_READ_ONLY = "READ_ONLY";
  public static final String STATE_SUSPENDED = "SUSPENDED";
  public static final String STATE_ARCHIVED = "ARCHIVED";

  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(nullable = false, unique = true, length = 80)
  private String tenantKey;
  @Column(nullable = false, length = 160)
  private String name;
  @Column(nullable = false, length = 30)
  private String status = "ACTIVE";
  @Column(nullable = false, length = 64)
  private String timezone = "UTC";
  @Column(nullable = false, length = 20)
  private String locale = "en";
  @Column(nullable = false, length = 10)
  private String currency = "USD";
  @Column(name = "data_region", nullable = false, length = 60)
  private String dataRegion = "default";
  @Column(name = "plan_key", nullable = false, length = 60)
  private String planKey = "COMMUNITY";
  @Column(name = "lifecycle_state", nullable = false, length = 30)
  private String lifecycleState = STATE_ACTIVE;
  @Column(name = "read_only_reason", length = 300)
  private String readOnlyReason;
  @Column(name = "suspended_at")
  private Instant suspendedAt;
  @Column(name = "archived_at")
  private Instant archivedAt;
  @Version
  @Column(nullable = false)
  private long version;
  @Column(nullable = false)
  private Instant createdAt = Instant.now();

  /** A suspended or archived tenant is rejected before any business handler runs. */
  public boolean acceptsRequests() {
    return STATE_ACTIVE.equals(lifecycleState) || STATE_READ_ONLY.equals(lifecycleState);
  }

  /** Read-only tenants may still serve GET traffic but never accept a write. */
  public boolean acceptsWrites() {
    return STATE_ACTIVE.equals(lifecycleState);
  }
}
