package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.Instant;

@Entity
@Table(name = "teams", uniqueConstraints = @UniqueConstraint(name = "uq_team_key", columnNames = {"tenant_id", "team_key"}))
@Getter @Setter @NoArgsConstructor
public class Team {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "team_key", nullable = false, length = 80)
  private String teamKey;
  @Column(nullable = false, length = 160)
  private String name;
  @Column(length = 500)
  private String description;
  @Column(name = "game_id")
  private Long gameId;
  @Column(nullable = false)
  private boolean enabled = true;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
