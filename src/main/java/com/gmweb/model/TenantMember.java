package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "tenant_members", uniqueConstraints = @UniqueConstraint(name = "uq_tenant_member", columnNames = {"tenant_id", "user_id"}))
@Getter @Setter @NoArgsConstructor
public class TenantMember {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "user_id", nullable = false)
  private Long userId;
  @Column(nullable = false, length = 30)
  private String role = "OPERATOR";
  @Column(nullable = false)
  private boolean enabled = true;
  /** Temporary authorization expiry. Null means no scheduled offboarding. */
  @Column(name = "expires_at")
  private Instant expiresAt;
  @Column(name = "offboarded_at")
  private Instant offboardedAt;

  public boolean isActiveAt(Instant now) {
    return enabled && offboardedAt == null && (expiresAt == null || expiresAt.isAfter(now));
  }
}
