package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.Instant;

@Entity
@Table(name = "team_members", uniqueConstraints = @UniqueConstraint(name = "uq_team_member", columnNames = {"team_id", "user_id"}))
@Getter @Setter @NoArgsConstructor
public class TeamMember {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "team_id", nullable = false)
  private Long teamId;
  @Column(name = "user_id", nullable = false)
  private Long userId;
  @Column(name = "team_role", nullable = false, length = 60)
  private String teamRole = "MEMBER";
  @Column(nullable = false)
  private boolean enabled = true;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
