package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "page_definitions")
@Getter
@Setter
@NoArgsConstructor
public class PageDefinition {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private Long tenantId = 1L;
  private String pageKey;
  private String moduleKey;
  private String name;
  private String route;
  @Column(length = 8000) private String configJson;
  private boolean enabled = true;
  private boolean published;
  private Long activeRevision;
  private Long draftRevision;
  @Version private long version;
}
