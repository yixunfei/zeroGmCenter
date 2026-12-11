package com.gmweb.model;
import jakarta.persistence.*; import lombok.*; import java.time.LocalDateTime;
@Entity @Table(name="funnel_events") @Getter @Setter @NoArgsConstructor
public class FunnelEvent { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id; @Column(name="tenant_id", nullable=false) Long tenantId=1L; @Column(nullable=false) String playerId; @Column(nullable=false) String funnelName; @Column(nullable=false) String stepName; @Column(nullable=false) int stepOrder; @Column(nullable=false) LocalDateTime eventTime; String channel; String region; }
