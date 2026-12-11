package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Field-level classification and permission policy (roadmap 4.8). View, edit, search and
 * export are separate decisions, and a masked field is masked everywhere it is rendered.
 */
@Entity
@Table(name = "field_policies", uniqueConstraints = @UniqueConstraint(name = "uq_field_policy", columnNames = {"tenant_id", "resource_kind", "field_name"}))
@Getter @Setter @NoArgsConstructor
public class FieldPolicy {
  public static final String PUBLIC = "PUBLIC";
  public static final String INTERNAL = "INTERNAL";
  public static final String PII = "PII";
  public static final String FINANCIAL = "FINANCIAL";
  public static final String SECRET = "SECRET";

  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "resource_kind", nullable = false, length = 60)
  private String resourceKind;
  @Column(name = "field_name", nullable = false, length = 120)
  private String fieldName;
  @Column(nullable = false, length = 30)
  private String classification = INTERNAL;
  @Column(nullable = false)
  private boolean masked;
  @Column(name = "mask_pattern", length = 60)
  private String maskPattern;
  @Column(name = "view_permission", length = 180)
  private String viewPermission;
  @Column(name = "edit_permission", length = 180)
  private String editPermission;
  @Column(name = "search_permission", length = 180)
  private String searchPermission;
  @Column(name = "export_permission", length = 180)
  private String exportPermission;
  @Column(nullable = false)
  private boolean enabled = true;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
