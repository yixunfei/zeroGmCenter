package com.gmweb.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.Getter;
import lombok.Setter;

/** A reserved claim is also the durable request for reward delivery. */
@Entity
@Table(name = "redeem_claims")
@Getter
@Setter
public class RedeemClaim {
  public static final String RESERVED = "RESERVED";
  public static final String DISPATCHING = "DISPATCHING";
  public static final String UNKNOWN = "UNKNOWN";
  public static final String APPLIED = "APPLIED";
  public static final String REJECTED = "REJECTED";

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(nullable = false)
  private long tenantId;
  @Column(nullable = false)
  private long gameId;
  @Column(nullable = false)
  private long environmentId;
  @Column(nullable = false)
  private long batchId;
  @Column(nullable = false)
  private long codeId;
  @Column(nullable = false, length = 128)
  private String playerRef;
  @Column(nullable = false, length = 64)
  private String playerKey;
  @Column(nullable = false, length = 64)
  private String requestKeyHash;
  @Column(nullable = false, length = 64)
  private String requestHash;
  @Column(nullable = false, length = 160)
  private String rewardKey;
  @Column(nullable = false, length = 60)
  private String rewardVersion;
  @Column(nullable = false, length = 24)
  private String status = RESERVED;
  @Column(nullable = false)
  private Instant createdAt;
  @Column(length = 36)
  private String operationId;
  @Column(length = 128)
  private String deliveryBindingStamp;
  private Instant dispatchedAt;
  @Column(length = 160)
  private String gameReceiptReference;
  private Instant settledAt;
}
