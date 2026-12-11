package com.gmweb.service;

import com.gmweb.model.User;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;

@Service
public class AuthService {
  private final UserRepository users;
  private final TenantRepository tenants;
  private final int maxAttempts;
  private final long lockMinutes;

  public AuthService(UserRepository users, TenantRepository tenants,
      @Value("${app.auth.max-failed-attempts:5}") int maxAttempts,
      @Value("${app.auth.lock-minutes:15}") long lockMinutes) {
    this.users = users;
    this.tenants = tenants;
    this.maxAttempts = maxAttempts;
    this.lockMinutes = lockMinutes;
  }

  // Authentication failure must commit the failed-attempt counter and account lock.
  @Transactional(noRollbackFor = BadCredentialsException.class)
  public User authenticate(String username, String password, String tenantKey, PasswordEncoder encoder) {
    User user = users.findForAuthentication(username).orElseThrow(this::invalidCredentials);
    if (tenantKey != null && !tenantKey.isBlank()) {
      var tenant = tenants.findByTenantKey(tenantKey).orElseThrow(this::invalidCredentials);
      if (!tenant.getId().equals(user.getTenantId())) throw invalidCredentials();
    }
    LocalDateTime now = LocalDateTime.now();
    if (!user.isEnabled() || user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
      throw invalidCredentials();
    }
    if (user.getLockedUntil() != null) {
      user.setFailedLoginAttempts(0);
      user.setLockedUntil(null);
    }
    if (!encoder.matches(password, user.getPassword())) {
      user.setFailedLoginAttempts(user.getFailedLoginAttempts() + 1);
      if (user.getFailedLoginAttempts() >= maxAttempts) user.setLockedUntil(now.plusMinutes(lockMinutes));
      users.save(user);
      throw invalidCredentials();
    }
    user.setFailedLoginAttempts(0);
    user.setLockedUntil(null);
    return users.save(user);
  }

  private BadCredentialsException invalidCredentials() {
    return new BadCredentialsException("Invalid credentials");
  }
}
