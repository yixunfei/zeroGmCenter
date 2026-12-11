package com.gmweb.routing;

import jakarta.persistence.*;
import lombok.*;

@Entity @Table(name = "logical_datasets") @Getter @Setter @NoArgsConstructor
public class Dataset {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long gameId;
  @Column(name = "dataset_key") private String key;
  private String name;
  @Column(length = 16000) private String fieldsJson;
  @Version private long version;
}
