package com.gmweb.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "player_item_grant_batches")
@Getter @Setter @NoArgsConstructor
public class PlayerItemGrantBatch {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(nullable = false)
  private Long tenantId;
  @Column(nullable = false)
  private Long gameId;
  @Column(nullable = false)
  private Long environmentId;
  @Column(nullable = false, length = 100)
  private String submitter;
  @Column(nullable = false, length = 160)
  private String idempotencyKey;
  @Column(nullable = false, length = 64)
  private String requestHash;
  @Column(nullable = false)
  private Instant createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
}
