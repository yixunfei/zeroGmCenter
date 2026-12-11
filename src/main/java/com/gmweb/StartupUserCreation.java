package com.gmweb;

import com.gmweb.model.User;
import com.gmweb.service.UserCreationPersistence;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Owns each opt-in startup creation from its initial read through assignment and commit. */
@Service
public class StartupUserCreation {
  private final PasswordEncoder encoder;
  private final UserCreationPersistence creation;

  public StartupUserCreation(PasswordEncoder encoder, UserCreationPersistence creation) {
    this.encoder = encoder;
    this.creation = creation;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void bootstrap(String username, String password, long tenantId) {
    creation.requireOwner();
    if (creation.hasAnyUsers()) return;
    String account = username == null ? "" : username.trim();
    if (!account.matches("[A-Za-z][A-Za-z0-9_.-]{2,99}"))
      throw new IllegalStateException("BOOTSTRAP_ADMIN_USERNAME must be a valid account name");
    if (password == null || password.length() < 12)
      throw new IllegalStateException("BOOTSTRAP_ADMIN_PASSWORD must contain at least 12 characters");
    if (tenantId < 1) throw new IllegalStateException("BOOTSTRAP_ADMIN_TENANT_ID must be positive");
    create(account, password, "ADMIN", tenantId);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void demo(String password) {
    creation.requireOwner();
    if (creation.usernameExists("operator")) return;
    create("operator", password, "OPERATOR", 1L);
  }

  private void create(String username, String password, String role, long tenantId) {
    User user = new User();
    user.setUsername(username);
    user.setPassword(encoder.encode(password));
    user.setRole(role);
    user.setTenantId(tenantId);
    user.setEnabled(true);
    creation.insertAndAssign(user);
  }
}
