package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A saved or shared filter set bound to a query definition (roadmap 4.3). */
@Entity
@Table(name = "saved_views", uniqueConstraints = @UniqueConstraint(name = "uq_saved_view", columnNames = {"tenant_id", "query_key", "view_key"}))
@Getter @Setter @NoArgsConstructor
public class SavedView {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "query_key", nullable = false, length = 160)
  private String queryKey;
  @Column(name = "view_key", nullable = false, length = 160)
  private String viewKey;
  @Column(nullable = false, length = 160)
  private String name;
  @Column(name = "filters_json", nullable = false, length = 8000)
  private String filtersJson;
  @Column(nullable = false)
  private boolean shared;
  @Column(length = 100)
  private String owner;
  @Column(name = "team_key", length = 120) private String teamKey;
  @Column(name = "updated_at", nullable = false) private Instant updatedAt = Instant.now();
  @Version private long version;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
