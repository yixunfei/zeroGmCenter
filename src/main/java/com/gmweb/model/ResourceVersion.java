package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** An immutable snapshot of a resource definition (roadmap 4.2). */
@Entity
@Table(name = "resource_versions", uniqueConstraints = @UniqueConstraint(name = "uq_resource_version", columnNames = {"resource_id", "version_number"}))
@Getter @Setter @NoArgsConstructor
public class ResourceVersion {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "resource_id", nullable = false)
  private Long resourceId;
  @Column(name = "version_number", nullable = false)
  private int versionNumber;
  @Column(nullable = false, length = 20)
  private String status = "DRAFT";
  @Column(name = "schema_json", nullable = false, length = 16000)
  private String schemaJson;
  @Column(name = "content_hash", nullable = false, length = 64)
  private String contentHash;
  @Column(name = "change_note", length = 500)
  private String changeNote;
  @Column(name = "created_by", length = 100)
  private String createdBy;
  @Column(name = "published_by", length = 100)
  private String publishedBy;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
  @Column(name = "published_at")
  private Instant publishedAt;
}
