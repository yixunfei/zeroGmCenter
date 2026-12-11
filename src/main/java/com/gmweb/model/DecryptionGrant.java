package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Time-boxed, approved unmasking of a sensitive field (roadmap 4.8). */
@Entity
@Table(name = "decryption_grants")
@Getter @Setter @NoArgsConstructor
public class DecryptionGrant {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "field_policy_id", nullable = false)
  private Long fieldPolicyId;
  @Column(name = "resource_kind", nullable = false, length = 60)
  private String resourceKind;
  @Column(name = "resource_id", length = 180)
  private String resourceId;
  @Column(nullable = false, length = 500)
  private String reason;
  @Column(name = "granted_to", nullable = false, length = 100)
  private String grantedTo;
  @Column(name = "approved_by", length = 100)
  private String approvedBy;
  @Column(nullable = false, length = 20)
  private String status = "PENDING";
  @Column(name = "expires_at")
  private Instant expiresAt;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();

  public boolean isUsableAt(Instant now) {
    return "APPROVED".equals(status) && (expiresAt == null || expiresAt.isAfter(now));
  }
}
