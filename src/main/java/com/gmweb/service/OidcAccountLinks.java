package com.gmweb.service;

import com.gmweb.config.OidcSettings;
import com.gmweb.model.OidcAccountLink;
import com.gmweb.model.User;
import com.gmweb.repo.OidcAccountLinkRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Maps a verified external identity to a specific existing tenant user. */
@Service
public class OidcAccountLinks {
  public record View(long id, long userId, String issuer, boolean enabled, Instant updatedAt) {}
  public record SessionLink(long id, long generation) {}
  public record LinkedUser(User user, SessionLink link) {}

  private final OidcAccountLinkRepository links;
  private final UserRepository users;
  private final OidcSettings settings;
  private final AuditService audit;

  public OidcAccountLinks(OidcAccountLinkRepository links, UserRepository users, OidcSettings settings, AuditService audit) {
    this.links = links;
    this.users = users;
    this.settings = settings;
    this.audit = audit;
  }

  public List<View> list() {
    return links.findByTenantIdOrderByIdDesc(TenantContext.require()).stream().map(OidcAccountLinks::view).toList();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public View bind(long userId, String subject, String actor) {
    if (!settings.isEnabled() || settings.getIssuer() == null) throw new IllegalArgumentException("OIDC provider is disabled");
    requireSubject(subject);
    long tenant = TenantContext.require();
    users.findByTenantIdAndId(tenant, userId).filter(User::isEnabled)
        .orElseThrow(() -> new IllegalArgumentException("OIDC account target is unavailable"));
    String hash = hash(settings.getIssuer(), subject);
    OidcAccountLink link = links.lockIdentity(hash).orElse(null);
    if (link == null) {
      link = new OidcAccountLink();
      link.setTenantId(tenant);
      link.setUserId(userId);
      link.setIssuer(settings.getIssuer());
      link.setIdentityHash(hash);
      links.save(link);
    } else {
      if (link.getTenantId() != tenant || link.getUserId() != userId)
        throw new OperationConflictException("External identity is already linked");
      if (link.isEnabled()) return view(link);
      link.setEnabled(true);
      link.setGeneration(link.getGeneration() + 1);
      link.setUpdatedAt(Instant.now());
    }
    audit.record(actor, "OIDC_ACCOUNT_LINKED", link.getId().toString(), "userId=" + userId);
    return view(link);
  }

  @Transactional
  public View revoke(long id, String actor) {
    OidcAccountLink link = links.lockTenantLink(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("OIDC link is unavailable"));
    if (!link.isEnabled()) return view(link);
    link.setEnabled(false);
    link.setGeneration(link.getGeneration() + 1);
    link.setUpdatedAt(Instant.now());
    audit.record(actor, "OIDC_ACCOUNT_UNLINKED", link.getId().toString(), "userId=" + link.getUserId());
    return view(link);
  }

  public LinkedUser resolve(String issuer, String subject) {
    if (!settings.isEnabled() || !Objects.equals(settings.getIssuer(), issuer)) throw unavailable();
    requireSubject(subject);
    OidcAccountLink link = links.findByIdentityHashAndEnabledTrue(hash(issuer, subject)).orElseThrow(OidcAccountLinks::unavailable);
    return new LinkedUser(user(link.getTenantId(), link.getUserId()), new SessionLink(link.getId(), link.getGeneration()));
  }

  public LinkedUser resume(long tenant, long userId, SessionLink link) {
    User user = user(tenant, userId);
    if (!active(user, link)) throw unavailable();
    return new LinkedUser(user, link);
  }

  public boolean active(User user, SessionLink link) {
    return settings.isEnabled() && links.findById(link.id()).filter(row -> row.isEnabled()
        && row.getGeneration() == link.generation() && row.getTenantId() == user.getTenantId()
        && row.getUserId() == user.getId() && Objects.equals(row.getIssuer(), settings.getIssuer())).isPresent();
  }

  private User user(long tenant, long id) {
    return users.findByTenantIdAndId(tenant, id).filter(User::isEnabled).orElseThrow(OidcAccountLinks::unavailable);
  }

  private static void requireSubject(String subject) {
    if (subject == null || subject.isBlank() || subject.length() > 255 || subject.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("OIDC subject is invalid");
  }

  private static String hash(String issuer, String subject) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest((issuer + "\u0000" + subject).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static View view(OidcAccountLink link) {
    return new View(link.getId(), link.getUserId(), link.getIssuer(), link.isEnabled(), link.getUpdatedAt());
  }

  private static BadCredentialsException unavailable() {
    return new BadCredentialsException("OIDC identity is unavailable");
  }
}
