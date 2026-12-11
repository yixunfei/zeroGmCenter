package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity @Table(name="idempotency_records") @Getter @Setter @NoArgsConstructor
public class IdempotencyRecord {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; private Long tenantId = 1L;
  @Column(nullable=false, unique=true) private String idempotencyKey;
  @Column(nullable=false) private String operationKind;
  @Column(nullable=false, length=128) private String requestHash;
  private String operationId;
  @Column(nullable=false) private String status;
  private int targetCount;
  @Column(length=2000) private String resultMessage;
  private Instant createdAt;
  private Instant updatedAt;
  @PrePersist void beforeInsert(){ createdAt=Instant.now(); updatedAt=createdAt; }
  @PreUpdate void beforeUpdate(){ updatedAt=Instant.now(); }
}
