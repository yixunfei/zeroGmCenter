package com.gmweb;

import com.gmweb.model.User;
import com.gmweb.service.UserCreationPersistence;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DemoDataConfigTest {
  @Test
  void demoSeedIsDisabledByDefaultAndUnavailableInProd() {
    var conditional = DemoDataConfig.class.getAnnotation(ConditionalOnProperty.class);
    assertThat(conditional.name()).containsExactly("app.demo-data.enabled");
    assertThat(conditional.havingValue()).isEqualTo("true");
    assertThat(conditional.matchIfMissing()).isFalse();
    assertThat(DemoDataConfig.class.getAnnotation(Profile.class).value()).containsExactly("!prod");
  }

  @Test
  void explicitDemoSeedCreatesOperatorWithConfiguredPassword() throws Exception {
    PasswordEncoder encoder = mock(PasswordEncoder.class);
    UserCreationPersistence persistence = mock(UserCreationPersistence.class);
    when(persistence.usernameExists("operator")).thenReturn(false);
    when(encoder.encode("configured-demo-password")).thenReturn("encoded-password");

    new DemoDataConfig().seedDemoUser(new StartupUserCreation(encoder, persistence), "configured-demo-password").run();

    var captor = org.mockito.ArgumentCaptor.forClass(User.class);
    verify(persistence).insertAndAssign(captor.capture());
    assertThat(captor.getValue().getUsername()).isEqualTo("operator");
    assertThat(captor.getValue().getPassword()).isEqualTo("encoded-password");
    assertThat(captor.getValue().getRole()).isEqualTo("OPERATOR");
  }
}
