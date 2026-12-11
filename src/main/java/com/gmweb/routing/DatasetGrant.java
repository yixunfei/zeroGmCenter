package com.gmweb.routing;

import jakarta.persistence.*;
import lombok.*;

@Entity @Table(name = "dataset_grants") @Getter @Setter @NoArgsConstructor
public class DatasetGrant {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long datasetId;
  private String subjectType;
  private String subject;
  @Column(length = 4000) private String scopeJson;
}
