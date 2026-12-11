package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity
@Table(name = "lifecycle_commands",
    uniqueConstraints = @UniqueConstraint(name = "uq_lifecycle_command_key", columnNames = {"tenant_id", "command_key"}),
    indexes = @Index(name = "idx_lifecycle_command_status", columnList = "tenant_id,status,created_at"))
@Getter @Setter @NoArgsConstructor
public class LifecycleCommand {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  @Column(name="tenant_id", nullable=false) private Long tenantId;
  @Column(name="command_key", nullable=false, length=200) private String commandKey;
  @Column(name="resource_kind", nullable=false, length=80) private String resourceKind;
  @Column(name="resource_id", length=180) private String resourceId;
  @Column(nullable=false, length=40) private String action;
  @Column(name="expected_revision", length=100) private String expectedRevision;
  @Column(length=10000) private String payload;
  @Column(nullable=false, length=30) private String status = "QUEUED";
  @Column(nullable=false) private int attemptCount;
  @Column(nullable=false) private int maxAttempts = 3;
  @Column(name="failure_class", length=30) private String failureClass;
  @Column(name="last_error", length=2000) private String lastError;
  @Column(name="compensation_state", nullable=false, length=30) private String compensationState = "NOT_REQUIRED";
  @Column(length=100) private String actor;
  @Column(name="trace_id", length=100) private String traceId;
  @Column(name="workflow_instance_id") private Long workflowInstanceId;
  @Column(length=2000) private String result;
  @Column(nullable=false) private Instant createdAt = Instant.now();
  @Column(nullable=false) private Instant updatedAt = Instant.now();
  @PreUpdate void touch() { updatedAt = Instant.now(); }
}
