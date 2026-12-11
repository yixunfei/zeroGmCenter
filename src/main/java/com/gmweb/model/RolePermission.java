package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;

@Entity @Table(name="role_permissions", uniqueConstraints=@UniqueConstraint(name="uq_role_permission", columnNames={"role_id","permission_id"})) @Getter @Setter @NoArgsConstructor
public class RolePermission {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  @Column(name="role_id", nullable=false) private Long roleId;
  @Column(name="permission_id", nullable=false) private Long permissionId;
}
