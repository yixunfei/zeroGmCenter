package com.gmweb.questions;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity @Table(name = "dataset_dashboard_cards") @Getter @Setter @NoArgsConstructor
public class DashboardCard {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long dashboardId;
  private long questionId;
  private long questionVersion;
  @Column(length = 160) private String title;
  @Column(length = 2000) private String paramsJson;
  @Column(length = 2000) private String stampJson;
  @Column(length = 8) private String view;
  @Column(length = 100) private String groupField;
  @Column(length = 100) private String metricField;
  private int position;
  private long updatedBy;
  private Instant updatedAt = Instant.now();
}
