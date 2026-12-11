package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity @Table(name="resource_scopes", uniqueConstraints=@UniqueConstraint(name="uq_resource_scope", columnNames={"tenant_id","scope_type","scope_key"})) @Getter @Setter @NoArgsConstructor
public class ResourceScope {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  @Column(name="tenant_id", nullable=false) private Long tenantId;
  @Column(name="scope_type", nullable=false, length=50) private String scopeType;
  @Column(name="scope_key", nullable=false, length=150) private String scopeKey;
  @Column(name="scope_value", length=500) private String scopeValue;
  @Column(nullable=false) private boolean enabled=true;
  @Column(nullable=false) private Instant createdAt=Instant.now();
}
