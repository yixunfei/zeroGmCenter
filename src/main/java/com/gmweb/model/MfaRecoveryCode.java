package com.gmweb.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "mfa_recovery_codes")
@Getter
@Setter
public class MfaRecoveryCode {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(nullable = false)
  private long tenantId;
  @Column(nullable = false)
  private long userId;
  @Column(nullable = false, length = 64)
  private String codeHash;
  @Column(nullable = false)
  private Instant createdAt;
  private Instant consumedAt;
  private Instant revokedAt;
}
