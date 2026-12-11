package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "audit_logs", indexes = {
    @Index(name = "idx_audit_tenant_time", columnList = "tenant_id,created_at"),
    @Index(name = "idx_audit_tenant_trace", columnList = "tenant_id,trace_id")
})
@Getter @Setter @NoArgsConstructor
public class AuditLog {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  private Long tenantId;
  private String operator;
  private String action;
  private String target;
  @Column(length = 2000)
  private String detail;
  @Column(name = "game_id")
  private Long gameId;
  @Column(name = "environment_id")
  private Long environmentId;
  @Column(name = "trace_id", length = 100)
  private String traceId;
  private Instant createdAt = Instant.now();

  public AuditLog(String operator, String action, String target, String detail) {
    this.operator = operator;
    this.action = action;
    this.target = target;
    this.detail = detail;
  }
}
