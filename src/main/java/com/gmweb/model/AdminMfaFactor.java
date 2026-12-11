package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** TOTP/WebAuthn factor for administrator accounts (roadmap 4.8). */
@Entity
@Table(name = "admin_mfa_factors", uniqueConstraints = @UniqueConstraint(name = "uq_mfa_factor", columnNames = {"tenant_id", "user_id", "factor_type"}))
@Getter @Setter @NoArgsConstructor
public class AdminMfaFactor {
  public static final String TOTP = "TOTP";
  public static final String WEBAUTHN = "WEBAUTHN";

  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "user_id", nullable = false)
  private Long userId;
  @Column(name = "factor_type", nullable = false, length = 20)
  private String factorType = TOTP;
  /** Name of the secret provider reference; the seed itself is never stored here. */
  @Column(name = "secret_reference", nullable = false, length = 255)
  private String secretReference;
  @Column(length = 120)
  private String label;
  @Column(nullable = false)
  private boolean confirmed;
  @Column(nullable = false)
  private boolean enabled = true;
  @Column(name = "last_used_at")
  private Instant lastUsedAt;
  @com.fasterxml.jackson.annotation.JsonIgnore
  @Column(name = "last_accepted_counter")
  private Long lastAcceptedCounter;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
