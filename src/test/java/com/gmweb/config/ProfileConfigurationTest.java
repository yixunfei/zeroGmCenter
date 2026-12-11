package com.gmweb.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

class ProfileConfigurationTest {
  private final YamlPropertySourceLoader loader = new YamlPropertySourceLoader();

  @Test
  void declaresAllDeploymentProfiles() throws Exception {
    assertThat(load("application-dev.yml").getProperty("spring.config.activate.on-profile")).isEqualTo("dev");
    assertThat(load("application-staging.yml").getProperty("spring.config.activate.on-profile")).isEqualTo("staging");
    assertThat(load("application-prod.yml").getProperty("spring.config.activate.on-profile")).isEqualTo("prod");
  }

  @Test
  void productionDoesNotContainSecretDefaultsAndKeepsHardening() throws Exception {
    var prod = load("application-prod.yml");
    assertThat(prod.getProperty("app.jwt.secret")).isEqualTo("${JWT_SECRET}");
    assertThat(prod.getProperty("remote.signing-secret")).isEqualTo("${REMOTE_SIGNING_SECRET}");
    assertThat(prod.getProperty("spring.datasource.password")).isEqualTo("${PROD_DATABASE_PASSWORD}");
    var environment = new org.springframework.mock.env.MockEnvironment();
    environment.getPropertySources().addLast(prod);
    assertThat(environment.getProperty("app.dynamic-api.allow-private", Boolean.class)).isFalse();
    environment.setProperty("DYNAMIC_API_ALLOW_PRIVATE", "true");
    assertThat(environment.getProperty("app.dynamic-api.allow-private", Boolean.class)).isTrue();
    assertThat(prod.getProperty("remote.follow-redirects")).isEqualTo(false);
    assertThat(prod.getProperty("remote.max-redirects")).isEqualTo(0);
  }

  @Test
  void profilesDeclareDatabaseJwtRemoteSsrfAndSchedulerSettings() throws Exception {
    for (String profile : new String[] {"dev", "staging", "prod"}) {
      var properties = load("application-" + profile + ".yml");
      assertThat(properties.containsProperty("spring.datasource.url")).isTrue();
      assertThat(properties.containsProperty("app.jwt.secret")).isTrue();
      assertThat(properties.containsProperty("remote.signing-secret")).isTrue();
      assertThat(properties.containsProperty("app.dynamic-api.allow-private")).isTrue();
      assertThat(properties.containsProperty("mail.scheduler.fixed-delay-ms")).isTrue();
    }
  }

  private PropertySource<?> load(String name) throws Exception {
    var sources = loader.load(name, new ClassPathResource(name));
    return sources.get(0);
  }
}
