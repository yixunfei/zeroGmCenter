package com.gmweb.model;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "page_assets")
@Getter
@Setter
public class PageAsset {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  private long tenantId;
  private long ownerId;
  private Long teamId;
  @Enumerated(EnumType.STRING)
  private Kind kind;
  private String name;
  private String tags;
  private String coverColor;
  private long revision;
  private Instant updatedAt;

  public enum Kind { PAGE, FRAGMENT, COMPONENT }
}
