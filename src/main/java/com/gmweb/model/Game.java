package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.Instant;

/** A game product owned by a tenant. Roadmap 4.1. */
@Entity
@Table(name = "games", uniqueConstraints = @UniqueConstraint(name = "uq_game_key", columnNames = {"tenant_id", "game_key"}))
@Getter @Setter @NoArgsConstructor
public class Game {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "game_key", nullable = false, length = 80)
  private String gameKey;
  @Column(nullable = false, length = 160)
  private String name;
  @Column(name = "package_name", length = 200)
  private String packageName;
  @Column(nullable = false, length = 200)
  private String platforms = "PC";
  @Column(name = "default_region", length = 60)
  private String defaultRegion;
  @Column(nullable = false, length = 30)
  private String status = "ACTIVE";
  @Column(name = "icon_url", length = 500)
  private String iconUrl;
  @Column(nullable = false)
  private boolean enabled = true;
  @Version
  @Column(nullable = false)
  private long version;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt = Instant.now();
}
