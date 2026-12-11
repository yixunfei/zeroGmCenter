package com.gmweb.queryexecution;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity
@Table(name = "dataset_schedules")
@Getter
@Setter
@NoArgsConstructor
public class DatasetSchedule {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false)
  private Long tenantId;

  @Column(nullable = false)
  private Long gameId;

  @Column(nullable = false, length = 100)
  private String owner;

  @Column(nullable = false, length = 160)
  private String name;

  @Column(nullable = false)
  private Long questionId;

  @Column(nullable = false)
  private long questionVersion;

  @Column(nullable = false)
  private int intervalMinutes;

  @Column(nullable = false)
  private boolean enabled = true;

  @Column(nullable = false)
  private Instant nextRunAt;

  private Instant lastRunAt;
  @Version private long version;

  @Column(nullable = false)
  private Instant createdAt = Instant.now();

  @Column(nullable = false)
  private Instant updatedAt = Instant.now();

  @Column(length = 500)
  private String failure;
}
