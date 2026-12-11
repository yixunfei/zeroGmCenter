package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter; import lombok.NoArgsConstructor; import lombok.Setter;
import java.time.LocalDateTime;

@Entity @Table(name="refresh_tokens", indexes={@Index(name="idx_refresh_hash", columnList="token_hash", unique=true)})
@Getter @Setter @NoArgsConstructor
public class RefreshToken {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; private Long tenantId = 1L;
 @ManyToOne(optional=false, fetch=FetchType.LAZY)
 @JoinColumn(name="user_id") private User user;
 @Column(name="token_hash", nullable=false, unique=true, length=128) private String tokenHash;
 @Column(name="expires_at", nullable=false) private LocalDateTime expiresAt;
 @Column(name="revoked_at") private LocalDateTime revokedAt;
 @Column(name="mfa_verified_at") private java.time.Instant mfaVerifiedAt;
 @Column(name="oidc_link_id") private Long oidcLinkId;
 @Column(name="oidc_link_generation") private Long oidcLinkGeneration;
 public boolean active(){return revokedAt==null && expiresAt.isAfter(LocalDateTime.now());}
}
