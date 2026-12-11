package com.gmweb.service;

import com.gmweb.model.User;
import com.gmweb.repo.UserRepository;
import com.gmweb.repo.RefreshTokenRepository;
import com.gmweb.security.TenantContext;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {
  private final UserRepository users;
  private final PasswordEncoder encoder;
  private final AuditService audit;
  private final RefreshTokenRepository refreshTokens;
  private final UserCreationPersistence creation;

  public UserService(UserRepository users, PasswordEncoder encoder, AuditService audit, RefreshTokenRepository refreshTokens,
      UserCreationPersistence creation) {
    this.users = users; this.encoder = encoder; this.audit = audit; this.refreshTokens = refreshTokens; this.creation = creation;
  }

  public Page<User> list(String username, Pageable pageable) {
    long tenantId = TenantContext.require();
    return username == null || username.isBlank() ? users.findByTenantId(tenantId, pageable)
        : users.findByTenantIdAndUsernameContainingIgnoreCase(tenantId, username, pageable);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public User create(String operator, String username, String password, String role) {
    creation.requireOwner();
    String normalizedUsername = username == null ? null : username.trim();
    if (normalizedUsername == null || normalizedUsername.isBlank()) {
      throw new IllegalArgumentException("Username must not be blank");
    }
    if (creation.usernameExists(normalizedUsername)) throw new IllegalArgumentException("Username already exists");
    User u = new User(); u.setUsername(normalizedUsername); u.setPassword(encoder.encode(password)); u.setRole(normalizeRole(role)); u.setEnabled(true);
    u.setTenantId(TenantContext.require());
    User saved = creation.insertAndAssign(u);
    audit.recordUserCreate(operator, saved.getUsername(), "role=" + saved.getRole()); return saved;
  }

  @Transactional
  public User setEnabled(String operator, long id, boolean enabled) {
    User u = find(id); u.setEnabled(enabled); invalidateSessions(u); audit.record(operator, enabled ? "USER_ENABLE" : "USER_DISABLE", u.getUsername(), "enabled=" + enabled); return users.save(u);
  }

  @Transactional
  public User setRole(String operator, long id, String role) {
    User u = find(id); u.setRole(normalizeRole(role)); invalidateSessions(u); audit.record(operator, "USER_ROLE_UPDATE", u.getUsername(), "role=" + u.getRole()); return users.save(u);
  }

  @Transactional
  public void changePassword(String operator, long id, String password, boolean reset) {
    User u = find(id); u.setPassword(encoder.encode(password)); invalidateSessions(u); users.save(u);
    audit.record(operator, reset ? "USER_PASSWORD_RESET" : "USER_PASSWORD_CHANGE", u.getUsername(), "password updated");
  }

  public User find(long id) { return users.findByTenantIdAndId(TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("User not found")); }
  private void invalidateSessions(User user) {
    user.setPermissionVersion(user.getPermissionVersion() + 1);
    refreshTokens.revokeForUser(user.getId(), java.time.LocalDateTime.now());
  }
  private String normalizeRole(String role) {
    if (role == null || role.isBlank()) return "OPERATOR";
    return role.trim().toUpperCase(java.util.Locale.ROOT);
  }
}
