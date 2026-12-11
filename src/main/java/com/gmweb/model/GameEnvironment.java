package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.Instant;

/** A dev/staging/prod environment under a game. Roadmap 4.1. */
@Entity
@Table(name = "game_environments", uniqueConstraints = @UniqueConstraint(name = "uq_game_environment", columnNames = {"tenant_id", "game_id", "environment_key"}))
@Getter @Setter @NoArgsConstructor
public class GameEnvironment {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "game_id", nullable = false)
  private Long gameId;
  @Column(name = "environment_key", nullable = false, length = 40)
  private String environmentKey;
  @Column(nullable = false, length = 120)
  private String name;
  @Column(nullable = false, length = 20)
  private String stage = "DEV";
  @Column(name = "data_source_id")
  private Long dataSourceId;
  @Column(name = "player_lookup_binding_id")
  private Long playerLookupBindingId;
  @Column(name = "player_assets_binding_id")
  private Long playerAssetsBindingId;
  @Column(name = "player_item_grant_command_key", length = 160)
  private String playerItemGrantCommandKey;
  @Column(name = "player_item_catalogue_binding_id")
  private Long playerItemCatalogueBindingId;
  @Column(name = "player_item_grant_max_quantity")
  private Integer playerItemGrantMaxQuantity;
  @Column(name = "player_item_grant_receipt_binding_id")
  private Long playerItemGrantReceiptBindingId;
  @Column(name = "player_status_command_key", length = 160)
  private String playerStatusCommandKey;
  @Column(name = "player_status_receipt_binding_id")
  private Long playerStatusReceiptBindingId;
  @Column(name = "player_chat_command_key", length = 160)
  private String playerChatCommandKey;
  @Column(name = "player_chat_receipt_binding_id")
  private Long playerChatReceiptBindingId;
  @Column(name = "player_kick_command_key", length = 160)
  private String playerKickCommandKey;
  @Column(name = "player_kick_receipt_binding_id")
  private Long playerKickReceiptBindingId;
  @Column(nullable = false, length = 30)
  private String status = "ACTIVE";
  @Column(name = "maintenance_window", length = 120)
  private String maintenanceWindow;
  @Column(name = "settings_json", length = 4000)
  private String settingsJson;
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
