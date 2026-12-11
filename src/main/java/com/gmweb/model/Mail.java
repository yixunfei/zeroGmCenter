package com.gmweb.model;
import jakarta.persistence.*; import lombok.*; import java.time.Instant;
@Entity @Getter @Setter @NoArgsConstructor
public class Mail {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  @Column(name="tenant_id", nullable=false) private Long tenantId;
  private String title; private String targetScope;
  @Column(length=4000) private String content;
  @Column(nullable=false) private String status="DRAFT";
  private Instant scheduledAt;
  @Column(nullable=false, length=64) private String timezone="UTC";
  private int retryCount;
  private Instant nextRetryAt;
  private Instant dispatchStartedAt;
  @Column(length=1000) private String errorSummary;
  @Version private long version;
  @Column(length=10000) private String requestPayload;
  @Column(unique=true) private String idempotencyKey;
}
