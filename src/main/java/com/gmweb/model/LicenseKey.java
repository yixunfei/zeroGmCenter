package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A signed, offline-verifiable license with an expiry grace window (roadmap 4.10). */
@Entity
@Table(name = "license_keys")
@Getter @Setter @NoArgsConstructor
public class LicenseKey {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "license_key", nullable = false, unique = true, length = 160)
  private String licenseKey;
  @Column(name = "plan_key", nullable = false, length = 60)
  private String planKey;
  @Column(length = 60)
  private String edition;
  @Column(nullable = false)
  private int seats;
  @Column(name = "license_json", nullable = false, length = 16000)
  private String licenseJson;
  @Column(nullable = false, length = 400)
  private String signature;
  @Column(nullable = false, length = 20)
  private String status = "ACTIVE";
  @Column(name = "issued_at", nullable = false)
  private Instant issuedAt = Instant.now();
  @Column(name = "expires_at", nullable = false)
  private Instant expiresAt;
  @Column(name = "grace_days", nullable = false)
  private int graceDays = 30;
  @Column(name = "revoked_at")
  private Instant revokedAt;

  /** A license keeps the platform usable during its grace window but is never silently perpetual. */
  public boolean isUsableAt(Instant now) {
    if (revokedAt != null) return false;
    return !now.isAfter(expiresAt.plusSeconds(graceDays * 86400L));
  }

  public boolean isInGrace(Instant now) {
    return revokedAt == null && now.isAfter(expiresAt) && isUsableAt(now);
  }
}
