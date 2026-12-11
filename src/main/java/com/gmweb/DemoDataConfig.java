package com.gmweb;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Optional local/demo seed data. It is deliberately disabled unless explicitly requested. */
@Configuration
@Profile("!prod")
@ConditionalOnProperty(name = "app.demo-data.enabled", havingValue = "true", matchIfMissing = false)
public class DemoDataConfig {
  @Bean
  CommandLineRunner seedDemoUser(
      StartupUserCreation creation,
      @Value("${app.demo-data.password:secret}") String demoPassword) {
    return args -> creation.demo(demoPassword);
  }
}
