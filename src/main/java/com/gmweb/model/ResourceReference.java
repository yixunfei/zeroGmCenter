package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** A declared dependency of one resource definition on another (roadmap 4.2). */
@Entity
@Table(name = "resource_references", uniqueConstraints = @UniqueConstraint(name = "uq_resource_reference", columnNames = {"resource_id", "reference_key"}))
@Getter @Setter @NoArgsConstructor
public class ResourceReference {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "resource_id", nullable = false)
  private Long resourceId;
  @Column(name = "reference_key", nullable = false, length = 200)
  private String referenceKey;
  @Column(name = "reference_kind", nullable = false, length = 60)
  private String referenceKind;
  @Column(nullable = false)
  private boolean optional;
}
