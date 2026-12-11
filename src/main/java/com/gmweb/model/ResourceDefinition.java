package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * The single configurable object in the platform (roadmap 4.2).
 *
 * <p>Every configurable thing — page, query, command, connector, domain pack — is a
 * resource definition with `key/kind/version/scope/schema/capabilities/permissions/ui/status`.
 * Runtime code reads only the PUBLISHED version, never the draft.
 */
@Entity
@Table(name = "resource_definitions", uniqueConstraints = @UniqueConstraint(name = "uq_resource_definition", columnNames = {"tenant_id", "resource_key"}))
@Getter @Setter @NoArgsConstructor
public class ResourceDefinition {
  public static final String DRAFT = "DRAFT";
  public static final String VALIDATING = "VALIDATING";
  public static final String PUBLISHED = "PUBLISHED";
  public static final String ACTIVE = "ACTIVE";
  public static final String RETIRED = "RETIRED";

  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "resource_key", nullable = false, length = 200)
  private String resourceKey;
  @Column(nullable = false, length = 60)
  private String kind;
  @Column(nullable = false, length = 60)
  private String scope = "TENANT";
  @Column(name = "game_id")
  private Long gameId;
  @Column(name = "environment_id")
  private Long environmentId;
  @Column(name = "schema_json", nullable = false, length = 16000)
  private String schemaJson = "{}";
  @Column(name = "capabilities_json", length = 4000)
  private String capabilitiesJson;
  @Column(name = "permissions_json", length = 4000)
  private String permissionsJson;
  @Column(name = "ui_json", length = 8000)
  private String uiJson;
  @Column(nullable = false, length = 20)
  private String status = DRAFT;
  @Column(name = "active_version_id")
  private Long activeVersionId;
  @Version
  @Column(nullable = false)
  private long version;
  @Column(name = "created_by", length = 100)
  private String createdBy;
  @Column(name = "updated_by", length = 100)
  private String updatedBy;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt = Instant.now();
}
