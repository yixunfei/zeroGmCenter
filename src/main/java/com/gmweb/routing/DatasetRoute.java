package com.gmweb.routing;

import jakarta.persistence.*;
import lombok.*;

@Entity @Table(name = "dataset_routes") @Getter @Setter @NoArgsConstructor
public class DatasetRoute {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long datasetId;
  private long bindingId;
  private String name;
  @Column(length = 4000) private String scopeJson;
  private int priority;
  private boolean enabled;
  @Version private long version;
}
