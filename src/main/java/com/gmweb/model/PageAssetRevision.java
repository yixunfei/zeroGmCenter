package com.gmweb.model;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "page_asset_revisions")
@Getter
@Setter
public class PageAssetRevision {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  private long assetId;
  private long revision;
  private String configJson;
  private Instant createdAt;
  private String createdBy;
}
