package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity @Table(name="member_role_assignments", uniqueConstraints=@UniqueConstraint(name="uq_member_role_scope", columnNames={"tenant_member_id","role_id","scope_id"})) @Getter @Setter @NoArgsConstructor
public class MemberRoleAssignment {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  @Column(name="tenant_member_id", nullable=false) private Long tenantMemberId;
  @Column(name="role_id", nullable=false) private Long roleId;
  @Column(name="scope_id", nullable=false) private Long scopeId;
  @Column(nullable=false) private boolean enabled=true;
  @Column(nullable=false) private Instant createdAt=Instant.now();
}
