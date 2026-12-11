package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.Instant;

@Entity
@Table(name = "operation_approvals", uniqueConstraints = @UniqueConstraint(name = "uq_operation_approval_idem", columnNames = "idempotency_key"))
@Getter @Setter @NoArgsConstructor
public class OperationApproval {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id; private Long tenantId = 1L;
  @Column(name = "operation_kind", nullable = false, length = 100) private String operationKind;
  @Column(name = "request_payload", nullable = false, length = 10000) private String requestPayload;
  @Column(name = "idempotency_key", nullable = false, unique = true, length = 200) private String idempotencyKey;
  @Column(name = "submitter_name", nullable = false, length = 100) private String submitterName;
  @Column(nullable = false, length = 30) private String status = "PENDING";
  @Column(name = "approver_name", length = 100) private String approverName;
  @Column(length = 2000) private String decisionReason;
  @Column(length = 2000) private String resultMessage;
  private String operationId;
  private int targetCount;
  private Instant createdAt;
  private Instant decidedAt;
  private Instant executedAt;
  @PrePersist void beforeInsert() { createdAt = Instant.now(); }
}
