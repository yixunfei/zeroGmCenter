package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity
@Table(name="tenant_brand_configs", uniqueConstraints=@UniqueConstraint(name="uq_brand_tenant", columnNames="tenant_id"))
@Getter @Setter @NoArgsConstructor
public class TenantBrandConfig {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  @Column(name="tenant_id", nullable=false) private Long tenantId;
  @Column(name="current_revision") private Long currentRevision;
  @Version @Column(nullable=false) private long version;
  @Column(name="updated_by", length=100) private String updatedBy;
  @Column(name="updated_at", nullable=false) private Instant updatedAt=Instant.now();
}
