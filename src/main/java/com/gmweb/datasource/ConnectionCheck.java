package com.gmweb.datasource;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity @Table(name = "connection_checks") @Getter @Setter @NoArgsConstructor
public class ConnectionCheck {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long dataSourceId;
  private long configVersion;
  private boolean success;
  private String verification;
  private String message;
  private long latencyMs;
  private Instant checkedAt = Instant.now();
}
