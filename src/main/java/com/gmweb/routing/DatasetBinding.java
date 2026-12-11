package com.gmweb.routing;

import jakarta.persistence.*;
import lombok.*;

@Entity @Table(name = "dataset_bindings") @Getter @Setter @NoArgsConstructor
public class DatasetBinding {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long datasetId;
  private long dataSourceId;
  private String name;
  @Column(length = 16000) private String definitionJson;
  private boolean enabled;
  @Version private long version;
}
