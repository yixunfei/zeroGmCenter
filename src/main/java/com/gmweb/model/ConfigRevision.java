package com.gmweb.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity
@Table(name = "config_revisions", indexes = {
    @Index(name = "idx_config_revision_resource", columnList = "tenant_id,resource_kind,resource_id,revision"),
    @Index(name = "idx_config_revision_stage", columnList = "tenant_id,resource_kind,resource_id,stage")
})
@Getter @Setter @NoArgsConstructor
public class ConfigRevision {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  @Column(name = "tenant_id", nullable = false) private Long tenantId;
  @Column(name = "resource_kind", nullable = false, length = 40) private String resourceKind;
  @Column(name = "resource_id", nullable = false) private Long resourceId;
  @Column(nullable = false) private long revision;
  @Column(nullable = false, length = 64) private String contentHash;
  @Column(nullable = false, length = 16000) private String snapshotJson;
  @Column(nullable = false, length = 20) private String stage = "DRAFT";
  @Column(nullable = false) private boolean enabled = true;
  @Column(nullable = false) private int canaryPercent;
  @Column(length = 100) private String createdBy;
  @Column(length = 100) private String publishedBy;
  @Column(nullable = false) private Instant createdAt = Instant.now();
  private Instant publishedAt;
  @JsonIgnore private Long pageReleaseCommandId;
}
