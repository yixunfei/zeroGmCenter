package com.gmweb.platform;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Development and container-friendly provider: the reference is an environment variable name. */
@Component
public class EnvSecretResolver implements SecretResolver {
  private final Environment environment;

  public EnvSecretResolver(Environment environment) {
    this.environment = environment;
  }

  @Override
  public String provider() {
    return "ENV";
  }

  @Override
  public String resolve(String reference) {
    if (reference == null || reference.isBlank()) throw new IllegalArgumentException("Secret reference is empty");
    String value = environment.getProperty(reference);
    if (value == null || value.isBlank()) throw new IllegalArgumentException("Secret is unavailable");
    return value;
  }
}
