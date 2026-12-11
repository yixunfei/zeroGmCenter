package com.gmweb.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity @Getter @Setter @NoArgsConstructor
public class Announcement {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  private Long tenantId;
  private String title;
  @Column(length=4000) private String content;
  private String region;
  private String status = "DRAFT";
  private Instant publishAt;
  private Instant unpublishedAt;
  private Instant scheduledPublishAt;
  private Instant scheduledExpireAt;
  @JsonIgnore private Instant dispatchStartedAt;
  @JsonIgnore private Long scheduledBy;
  @JsonIgnore @Column(length=64) private String dispatchDestination;
  @JsonIgnore @Column(length=64) private String receiptDestination;
  @JsonIgnore @Column(length=64) private String withdrawalDestination;
  @Column(length=36) private String deliveryOperationId;
  @JsonIgnore @Column(columnDefinition="LONGTEXT") private String schedulePayload;
  @Column(length=500) private String deliveryNote;
  @Column(length=36) private String withdrawalOperationId;
  @JsonIgnore private Instant withdrawalStartedAt;
  @Column(length=30) private String withdrawalStatus;

  public boolean isReceiptLookupAvailable() { return receiptDestination != null; }
  public boolean isWithdrawalAvailable() { return withdrawalDestination != null; }
}
