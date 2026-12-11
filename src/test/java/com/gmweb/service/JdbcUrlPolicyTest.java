package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class JdbcUrlPolicyTest {
  private final JdbcUrlPolicy policy = new JdbcUrlPolicy();

  @Test
  void acceptsSupportedMysqlH2AndPostgresUrls() {
    policy.validate("MYSQL", "jdbc:mysql://db.example.com:3306/game?useSSL=true");
    policy.validate("H2", "jdbc:h2:mem:test");
    policy.validate("POSTGRESQL", "jdbc:postgresql://db.example.com:5432/game");
  }

  @Test
  void rejectsUnknownTypesUnsafeProtocolsAndEmbeddedCredentials() {
    assertThatThrownBy(() -> policy.validate("POSTGRESQL", "jdbc:postgresql://db.example.com:5432/game?password=secret"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> policy.validate("MYSQL", "jdbc:h2:file:./game"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> policy.validate("MYSQL", "jdbc:mysql://db.example.com/game?password=secret"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> policy.validate("MYSQL", "jdbc:mysql://localhost:3306/game"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> policy.validate("H2", "jdbc:h2:file:./game;INIT=RUNSCRIPT FROM 'x'"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsUnsupportedOptionAndPrivateOrMalformedHosts() {
    assertThatThrownBy(() -> policy.validate("MYSQL", "jdbc:mysql://db.example.com/game?init=evil"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> policy.validate("MYSQL", "jdbc:mysql://db.example.com/game?unknown=value"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> policy.validate("MYSQL", "jdbc:mysql://127.0.0.1:3306/game"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> policy.validate("MYSQL", "jdbc:mysql://db.example.com:bad/game"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
