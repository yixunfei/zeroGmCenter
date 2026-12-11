package com.gmweb.datasource;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CredentialCipherTest {
  @Test void credentialsAreRandomizedAndBoundToTenant() {
    CredentialCipher cipher = new CredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));
    String value = cipher.encrypt("test-only-password", 1);
    assertThat(value).doesNotContain("test-only-password").isNotEqualTo(cipher.encrypt("test-only-password", 1));
    assertThat(cipher.decrypt(value, 1)).isEqualTo("test-only-password");
    assertThatThrownBy(() -> cipher.decrypt(value, 2)).isInstanceOf(IllegalStateException.class);
  }
  @Test void refusesMissingMasterKey() {
    assertThatThrownBy(() -> new CredentialCipher("").encrypt("test-only", 1))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("APP_DATA_PLATFORM_ENCRYPTION_KEY");
  }
}
