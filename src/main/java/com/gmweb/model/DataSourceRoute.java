package com.gmweb.model;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** A tenant-scoped route that binds a data source to a game/environment/zone and purpose. */
@Entity
@Table(name = "data_source_routes", uniqueConstraints = @UniqueConstraint(
    name = "uq_datasource_route",
    columnNames = {"tenant_id", "game_id", "environment_id", "zone_id", "purpose", "role", "data_source_id"}))
@Getter @Setter @NoArgsConstructor
public class DataSourceRoute {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;

  @Column(name = "data_source_id", nullable = false)
  private Long dataSourceId;

  @Column(name = "game_id")
  private Long gameId;

  @Column(name = "environment_id")
  private Long environmentId;

  @Column(name = "zone_id")
  private Long zoneId;

  @Column(name = "route_key", nullable = false, length = 120)
  private String routeKey;

  @Column(nullable = false, length = 40)
  private String purpose = "DEFAULT";

  @Column(nullable = false, length = 20)
  private String role = "PRIMARY";

  @Column(nullable = false)
  private int priority = 0;

  @Column(nullable = false)
  private int weight = 100;

  @Column(nullable = false)
  private boolean enabled = true;

  @Column(name = "health_status", nullable = false, length = 20)
  private String healthStatus = "UNKNOWN";

  @Column(name = "last_tested_at")
  private Instant lastTestedAt;

  @Column(name = "last_success_at")
  private Instant lastSuccessAt;

  @Column(name = "latency_ms")
  private Integer latencyMs;

  @Column(name = "last_error", length = 500)
  private String lastError;

  @Column(name = "consecutive_failures", nullable = false)
  private int consecutiveFailures = 0;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt = Instant.now();
}
