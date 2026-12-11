package com.gmweb;

import com.gmweb.model.User;
import com.gmweb.service.UserCreationPersistence;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class InitialAdminBootstrapTest {
  @Test
  void bootstrapIsOptIn() {
    var annotation = InitialAdminBootstrap.class.getAnnotation(ConditionalOnProperty.class);
    assertThat(annotation.name()).containsExactly("app.bootstrap-admin.enabled");
    assertThat(annotation.havingValue()).isEqualTo("true");
  }

  @Test
  void createsOnlyTheFirstAdminWithConfiguredCredentials() throws Exception {
    PasswordEncoder encoder = mock(PasswordEncoder.class);
    UserCreationPersistence persistence = mock(UserCreationPersistence.class);
    StartupUserCreation creation = new StartupUserCreation(encoder, persistence);
    when(persistence.hasAnyUsers()).thenReturn(false);
    when(encoder.encode("a-strong-password")).thenReturn("encoded");

    new InitialAdminBootstrap().bootstrapAdmin(creation, "first.admin", "a-strong-password", 1).run();

    var captor = org.mockito.ArgumentCaptor.forClass(User.class);
    verify(persistence).insertAndAssign(captor.capture());
    assertThat(captor.getValue().getUsername()).isEqualTo("first.admin");
    assertThat(captor.getValue().getPassword()).isEqualTo("encoded");
    assertThat(captor.getValue().getRole()).isEqualTo("ADMIN");
    assertThat(captor.getValue().getTenantId()).isEqualTo(1L);
  }

  @Test
  void existingUsersAndWeakCredentialsAreRejectedSafely() throws Exception {
    PasswordEncoder encoder = mock(PasswordEncoder.class);
    UserCreationPersistence persistence = mock(UserCreationPersistence.class);
    StartupUserCreation creation = new StartupUserCreation(encoder, persistence);
    when(persistence.hasAnyUsers()).thenReturn(true);
    new InitialAdminBootstrap().bootstrapAdmin(creation, "bad", "short", 1).run();
    verify(persistence, never()).insertAndAssign(any());

    when(persistence.hasAnyUsers()).thenReturn(false);
    assertThatThrownBy(() -> new InitialAdminBootstrap().bootstrapAdmin(creation, "admin", "short", 1).run())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("at least 12");
    verify(persistence, never()).insertAndAssign(any());
  }
}
