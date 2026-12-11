package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** The published route and immutable revision pointer of a page. */
@Entity
@Table(name = "page_publications")
@Getter
@Setter
@NoArgsConstructor
public class PagePublication {
  @Id private Long pageId;
  private long tenantId;
  @Column(length = 500, nullable = false) private String route;
  private long revision;

  public PagePublication(long pageId, long tenantId, String route, long revision) {
    this.pageId = pageId;
    this.tenantId = tenantId;
    this.route = route;
    this.revision = revision;
  }
}
