package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Declarative query contract (roadmap 4.3): fields, filters, sorting, paging,
 * aggregation, joins and visibility conditions. Runtime SQL is generated from this
 * definition; raw SQL is never accepted from a client.
 */
@Entity
@Table(name = "query_definitions", uniqueConstraints = @UniqueConstraint(name = "uq_query_definition", columnNames = {"tenant_id", "query_key"}))
@Getter @Setter @NoArgsConstructor
public class QueryDefinition {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "query_key", nullable = false, length = 160)
  private String queryKey;
  @Column(nullable = false, length = 160)
  private String name;
  @Column(name = "source_kind", nullable = false, length = 30)
  private String sourceKind = "JPA";
  @Column(name = "source_ref", length = 200)
  private String sourceRef;
  @Column(name = "definition_json", nullable = false, length = 16000)
  private String definitionJson;
  @Column(nullable = false, length = 20)
  private String status = "DRAFT";
  @Column(name = "access_roles", length = 500) private String accessRoles;
  @Column(name = "access_permissions", length = 1000) private String accessPermissions;
  @Column(name = "allowed_game_ids", length = 1000) private String allowedGameIds;
  @Column(name = "allowed_environment_ids", length = 1000) private String allowedEnvironmentIds;
  @Column(name = "allowed_zone_ids", length = 1000) private String allowedZoneIds;
  @Column(name = "export_allowed", nullable = false) private boolean exportAllowed = true;
  @Column(name = "export_approval_threshold", nullable = false) private int exportApprovalThreshold = 5000;
  @Column(name = "sharing_policy", nullable = false, length = 20) private String sharingPolicy = "PERSONAL_TEAM";
  @Version
  @Column(nullable = false)
  private long version;
  @Column(name = "created_by", length = 100)
  private String createdBy;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt = Instant.now();
}
