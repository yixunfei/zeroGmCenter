package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A signed, importable/exportable configuration package (roadmap 4.2). */
@Entity
@Table(name = "config_releases", uniqueConstraints = @UniqueConstraint(name = "uq_config_release", columnNames = {"tenant_id", "release_key"}))
@Getter @Setter @NoArgsConstructor
public class ConfigRelease {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "release_key", nullable = false, length = 160)
  private String releaseKey;
  @Column(name = "manifest_json", nullable = false, length = 16000)
  private String manifestJson;
  @Column(length = 200)
  private String signature;
  @Column(nullable = false, length = 20)
  private String status = "DRAFT";
  @Column(name = "dry_run_report", length = 8000)
  private String dryRunReport;
  @Column(name = "created_by", length = 100)
  private String createdBy;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
  @Column(name = "applied_at")
  private Instant appliedAt;
}
