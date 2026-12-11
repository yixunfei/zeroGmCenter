package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Feature entitlement granted by a plan or an add-on (roadmap 4.10). */
@Entity
@Table(name = "entitlements", uniqueConstraints = @UniqueConstraint(name = "uq_entitlement", columnNames = {"tenant_id", "feature_key"}))
@Getter @Setter @NoArgsConstructor
public class Entitlement {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "feature_key", nullable = false, length = 120)
  private String featureKey;
  @Column(name = "plan_key", nullable = false, length = 60)
  private String planKey;
  @Column(nullable = false)
  private boolean enabled = true;
  @Column(name = "limit_value")
  private Long limitValue;
  @Column(nullable = false, length = 30)
  private String source = "PLAN";
  @Column(name = "expires_at")
  private Instant expiresAt;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();

  public boolean isActiveAt(Instant now) {
    return enabled && (expiresAt == null || expiresAt.isAfter(now));
  }
}
