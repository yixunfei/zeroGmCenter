package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.Instant;

/** Named quota for a tenant. Roadmap 4.1 and 4.10. */
@Entity
@Table(name = "tenant_quotas", uniqueConstraints = @UniqueConstraint(name = "uq_tenant_quota", columnNames = {"tenant_id", "quota_key"}))
@Getter @Setter @NoArgsConstructor
public class TenantQuota {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "quota_key", nullable = false, length = 60)
  private String quotaKey;
  @Column(name = "limit_value", nullable = false)
  private long limitValue;
  @Column(name = "used_value", nullable = false)
  private long usedValue;
  @Column(nullable = false)
  private boolean enforced = true;
  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt = Instant.now();
}
