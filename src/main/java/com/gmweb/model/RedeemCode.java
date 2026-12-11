package com.gmweb.model;
import jakarta.persistence.*; import lombok.*;
@Entity @Table(name="redeem_code", uniqueConstraints=@UniqueConstraint(name="uk_redeem_code_code", columnNames="code")) @Getter @Setter @NoArgsConstructor
public class RedeemCode {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; private Long tenantId = 1L; @Column(nullable=false,unique=true) private String code; private String batchName; private String reward; private String status="ENABLED"; private Long batchId; private boolean redeemed=false;
 private int maxUses=1; private int usedCount; private int reservedCount; private java.time.Instant startsAt; private java.time.Instant expiresAt; @Column(length=1000) private String channels; @Column(length=1000) private String zoneIds; @Column(length=500) private String platforms; private java.time.Instant invalidatedAt; private java.time.Instant lastRedeemedAt; @Version private long version;
}
