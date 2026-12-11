package com.gmweb.questions;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity @Table(name = "dataset_dashboards") @Getter @Setter @NoArgsConstructor
public class Dashboard {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long gameId;
  private long ownerId;
  @Column(length = 160) private String name;
  @Column(length = 500) private String description;
  private String visibility;
  private Long teamId;
  @Version private long version;
  private Instant createdAt = Instant.now();
  private Instant updatedAt = Instant.now();
}
