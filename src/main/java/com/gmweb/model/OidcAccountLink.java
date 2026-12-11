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
@Table(name = "oidc_account_links")
@Getter
@Setter
public class OidcAccountLink {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(nullable = false)
  private long tenantId;
  @Column(nullable = false)
  private long userId;
  @Column(nullable = false, length = 512)
  private String issuer;
  @Column(nullable = false, length = 64)
  private String identityHash;
  @Column(nullable = false)
  private boolean enabled = true;
  @Column(nullable = false)
  private long generation = 1;
  @Column(nullable = false)
  private Instant createdAt = Instant.now();
  @Column(nullable = false)
  private Instant updatedAt = Instant.now();
}
