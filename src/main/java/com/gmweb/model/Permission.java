package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity @Table(name="permissions") @Getter @Setter @NoArgsConstructor
public class Permission {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  @Column(name="permission_key", nullable=false, unique=true, length=150) private String permissionKey;
  @Column(nullable=false, length=80) private String resource;
  @Column(nullable=false, length=80) private String action;
  @Column(length=500) private String description;
  @Column(nullable=false) private boolean enabled=true;
  @Column(nullable=false) private Instant createdAt=Instant.now();
}
