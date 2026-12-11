package com.gmweb.model;
import jakarta.persistence.*; import lombok.*; import java.time.LocalDateTime;
@Entity @Table(name="player_events") @Getter @Setter @NoArgsConstructor
public class PlayerEvent { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) Long id; @Column(name="tenant_id", nullable=false) Long tenantId=1L; @Column(nullable=false) String playerId; @Column(nullable=false) String eventName; @Column(nullable=false) LocalDateTime eventTime; String channel; String region; }
