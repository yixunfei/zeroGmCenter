package com.gmweb;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Creates the first administrator for a new private installation when explicitly enabled.
 * Existing users are never modified, so a restart cannot silently replace an account.
 */
@Configuration
@ConditionalOnProperty(name = "app.bootstrap-admin.enabled", havingValue = "true")
public class InitialAdminBootstrap {
  @Bean
  CommandLineRunner bootstrapAdmin(StartupUserCreation creation,
      @Value("${app.bootstrap-admin.username:}") String username,
      @Value("${app.bootstrap-admin.password:}") String password,
      @Value("${app.bootstrap-admin.tenant-id:1}") long tenantId) {
    return args -> creation.bootstrap(username, password, tenantId);
  }
}
