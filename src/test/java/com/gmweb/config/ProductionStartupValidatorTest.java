package com.gmweb.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

class ProductionStartupValidatorTest {
  @Test
  void rejectsDefaultJwtSecret() {
    var validator = new ProductionStartupValidator(
        "change-this-secret-key-at-least-32-bytes-long", "remote-secret", "database-secret");
    assertThatThrownBy(validator::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("JWT secret");
  }

  @Test
  void rejectsDefaultRemoteSigningSecret() {
    var validator = new ProductionStartupValidator("jwt-secret", "change-me", "database-secret");
    assertThatThrownBy(validator::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("remote signing secret");
  }

  @Test
  void rejectsDefaultDatabasePassword() {
    var validator = new ProductionStartupValidator("jwt-secret", "remote-secret", "change-me");
    assertThatThrownBy(validator::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("database password");
  }

  @Test
  void acceptsConfiguredProductionSecrets() {
    var validator = new ProductionStartupValidator("jwt-secret", "remote-secret", "database-secret");
    assertThatCode(validator::afterPropertiesSet).doesNotThrowAnyException();
  }
}
