package com.gmweb.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
@Entity @Table(name="api_definitions") @Getter @Setter @NoArgsConstructor
public class ApiDefinition {
  public enum Purpose {
    GENERAL, GAME_ITEM_CATALOGUE, ZONE_STATUS_PROBE, GAME_PLAYER_ASSETS, GAME_ITEM_GRANT_RECEIPT
  }

  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  private Long tenantId = 1L;
  private String name;
  private String moduleKey;
  private Long connectionId;
  private String method = "GET";
  @Column(length=1000) private String path;
  private String description;
  @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR)
  @Column(nullable=false, length=32) private Purpose purpose = Purpose.GENERAL;
  private boolean enabled = true;
  private boolean published = false;
}
