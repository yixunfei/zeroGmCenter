package com.gmweb.model;
import jakarta.persistence.*; import lombok.*; import java.math.BigDecimal; import java.time.LocalDateTime;
@Entity @Table(name="payment_transactions") @Getter @Setter @NoArgsConstructor
public class PaymentTransaction { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id; @Column(name="tenant_id", nullable=false) Long tenantId=1L; @Column(nullable=false,unique=true) String transactionId; @Column(nullable=false) String playerId; @Column(nullable=false,precision=19,scale=4) BigDecimal amount; @Column(nullable=false) String currency="USD"; @Column(nullable=false) String status; @Column(nullable=false) LocalDateTime transactionTime; String channel; String region; }
