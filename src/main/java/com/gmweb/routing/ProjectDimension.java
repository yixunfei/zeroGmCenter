package com.gmweb.routing;

import jakarta.persistence.*;
import lombok.*;

@Entity @Table(name = "project_dimensions") @Getter @Setter @NoArgsConstructor
public class ProjectDimension {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long gameId;
  private String kind;
  @Column(name = "dimension_key") private String key;
  private String name;
}
