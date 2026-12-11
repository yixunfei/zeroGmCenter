package com.gmweb.model;
import jakarta.persistence.*; import lombok.*; import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonIgnore;
@Entity @Table(name="redeem_code_batches") @Getter @Setter @NoArgsConstructor
public class RedeemCodeBatch {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; private Long tenantId = 1L; @Column(nullable=false) private String name; private int quantity;
 @Column(length=4000) private String rewardJson; private Instant expiresAt; private String status="ENABLED"; @Column(unique=true) private String idempotencyKey;
 @JsonIgnore @Column(length=100) private String fixedCode;
 private Long gameEnvironmentId;
 private int maxUsesPerPlayer = 1;
 private String codeType="RANDOM"; private String codePrefix; private boolean checksumEnabled; private int codeLength=16; private int maxUses=1; private int usedCount; private Instant startsAt;
 private String channels; @Column(length=1000) private String zoneIds; @Column(length=500) private String platforms; private String rewardPackageKey; private String rewardVersion; private boolean approvalRequired; private Instant invalidatedAt; private Instant extendedFrom; private String createdBy; @JsonIgnore @Column(length=1000000) private String importedCodesJson; private Instant updatedAt=Instant.now(); @Version private long version;
 @PreUpdate void touch(){updatedAt=Instant.now();}
}
