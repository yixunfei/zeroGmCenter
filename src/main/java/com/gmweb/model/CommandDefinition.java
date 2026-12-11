package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Declarative command contract (roadmap 4.4): input schema, target resolution, preview,
 * executor, compensator, risk level and required permission.
 */
@Entity
@Table(name = "command_definitions", uniqueConstraints = @UniqueConstraint(name = "uq_command_definition", columnNames = {"tenant_id", "command_key"}))
@Getter @Setter @NoArgsConstructor
public class CommandDefinition {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "command_key", nullable = false, length = 160)
  private String commandKey;
  @Column(nullable = false, length = 160)
  private String name;
  @Column(length = 60)
  private String category;
  @Column(name = "risk_level", nullable = false, length = 20)
  private String riskLevel = "LOW";
  @Column(name = "input_schema_json", nullable = false, length = 16000)
  private String inputSchemaJson;
  @Column(name = "target_spec_json", length = 4000)
  private String targetSpecJson;
  @Column(name = "preview_spec_json", length = 4000)
  private String previewSpecJson;
  @Column(name = "executor_kind", nullable = false, length = 40)
  private String executorKind = "REMOTE";
  @Column(name = "executor_ref", length = 300)
  private String executorRef;
  @Column(name = "compensator_ref", length = 300)
  private String compensatorRef;
  @Column(name = "approval_required", nullable = false)
  private boolean approvalRequired;
  @Column(nullable = false)
  private boolean idempotent = true;
  @Column(name = "requires_permission", length = 180)
  private String requiresPermission;
  @Column(nullable = false, length = 20)
  private String status = "DRAFT";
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
