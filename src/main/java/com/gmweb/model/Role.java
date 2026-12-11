package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity @Table(name="roles", uniqueConstraints=@UniqueConstraint(name="uq_role_identity", columnNames="identity_key")) @Getter @Setter @NoArgsConstructor
public class Role {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  @Column(name="role_key", nullable=false, length=80) private String roleKey;
  @Column(name="identity_key", nullable=false, unique=true, length=180) private String identityKey;
  @Column(name="tenant_id") private Long tenantId;
  @Column(name="display_name", nullable=false, length=120) private String displayName;
  @Column(nullable=false) private boolean builtIn;
  @Column(nullable=false) private boolean enabled=true;
  @Column(nullable=false) private Instant createdAt=Instant.now();
}
