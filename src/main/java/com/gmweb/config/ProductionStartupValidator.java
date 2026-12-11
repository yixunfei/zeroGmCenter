package com.gmweb.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Fails fast when staging or production uses local/default credentials. */
@Component
@Profile({"prod", "staging"})
public class ProductionStartupValidator implements InitializingBean {
  private static final String DEFAULT_JWT_SECRET = "change-this-secret-key-at-least-32-bytes-long";
  private static final String DEFAULT_REMOTE_SIGNING_SECRET = "change-me";
  private static final String DEFAULT_DATABASE_PASSWORD = "change-me";

  private final String jwtSecret;
  private final String remoteSigningSecret;
  private final String databasePassword;

  public ProductionStartupValidator(
      @Value("${app.jwt.secret}") String jwtSecret,
      @Value("${remote.signing-secret}") String remoteSigningSecret,
      @Value("${spring.datasource.password:}") String databasePassword) {
    this.jwtSecret = jwtSecret;
    this.remoteSigningSecret = remoteSigningSecret;
    this.databasePassword = databasePassword;
  }

  @Override
  public void afterPropertiesSet() {
    reject("JWT secret", jwtSecret, DEFAULT_JWT_SECRET);
    reject("remote signing secret", remoteSigningSecret, DEFAULT_REMOTE_SIGNING_SECRET);
    reject("database password", databasePassword, DEFAULT_DATABASE_PASSWORD);
  }

  private static void reject(String name, String value, String defaultValue) {
    if (value == null || value.isBlank() || defaultValue.equals(value)) {
      throw new IllegalStateException("Production startup rejected: configure a non-default " + name);
    }
  }
}
