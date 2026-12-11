package com.gmweb.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;

/**
 * HashiCorp Vault KV v2 provider (roadmap OPS-001). The reference is the KV path, e.g.
 * `secret/data/gmweb/remote-signing`. Vault's own token comes from the environment, so no
 * credential is ever stored in the database.
 */
@Component
public class VaultSecretResolver implements SecretResolver {
  private final WebClient client;
  private final String token;
  private final ObjectMapper mapper;

  public VaultSecretResolver(@Value("${app.platform.secrets.vault.address:}") String address,
      @Value("${app.platform.secrets.vault.token:}") String token, ObjectMapper mapper) {
    this.token = token;
    this.mapper = mapper;
    this.client = address == null || address.isBlank() ? null
        : WebClient.builder().baseUrl(address.endsWith("/") ? address.substring(0, address.length() - 1) : address).build();
  }

  @Override
  public String provider() {
    return "VAULT";
  }

  @Override
  public String resolve(String reference) {
    if (client == null || token == null || token.isBlank())
      throw new IllegalStateException("Vault provider is not configured");
    if (reference == null || !reference.matches("[A-Za-z0-9/_-]{1,200}"))
      throw new IllegalArgumentException("Vault reference is invalid");
    String body = client.get().uri("/v1/" + reference)
        .header("X-Vault-Token", token)
        .retrieve()
        .bodyToMono(String.class)
        .block(Duration.ofSeconds(5));
    try {
      JsonNode root = mapper.readTree(body == null ? "{}" : body);
      JsonNode data = root.path("data").path("data");
      if (data.isObject() && data.size() == 1) return data.elements().next().asText();
      JsonNode value = root.path("data").path("value");
      if (value.isTextual()) return value.asText();
      throw new IllegalArgumentException("Vault secret does not contain a single usable value");
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalArgumentException("Vault secret could not be parsed");
    }
  }
}
