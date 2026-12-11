package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.RemoteConnection;
import com.gmweb.model.SdkIntegration;
import com.gmweb.security.TenantContext;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.repo.SdkIntegrationRepository;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Executes the built-in HTTP_JSON SDK provider; no runtime package loading is permitted. */
@Service
public class SdkExecutionService {
  private final SdkIntegrationRepository integrations;
  private final RemoteConnectionRepository connections;
  private final RemoteHttpClient http;
  private final ObjectMapper mapper;
  private final SecretProvider secrets;

  public SdkExecutionService(SdkIntegrationRepository integrations, RemoteConnectionRepository connections,
                             RemoteHttpClient http, ObjectMapper mapper, SecretProvider secrets) {
    this.integrations = integrations; this.connections = connections; this.http = http; this.mapper = mapper; this.secrets = secrets;
  }

  public Mono<Object> execute(Long id, Map<String, Object> parameters) {
    SdkIntegration sdk = integrations.findByTenantIdAndId(TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("SDK integration not found"));
    if (!sdk.isEnabled()) throw new IllegalArgumentException("SDK integration is disabled");
    if (!"HTTP_JSON".equalsIgnoreCase(sdk.getSdkType())) throw new IllegalArgumentException("Unsupported SDK provider");
    RemoteConnection connection = sdk.getConnectionId() == null ? null : connections.findByTenantIdAndId(TenantContext.require(), sdk.getConnectionId()).orElse(null);
    if (connection == null || !connection.isEnabled()) throw new IllegalArgumentException("SDK connection is unavailable");
    JsonNode config;
    try { config = mapper.readTree(sdk.getConfigJson()); } catch (Exception e) { throw new IllegalArgumentException("SDK configJson must be valid JSON"); }
    JsonNode pathNode = config.get("path");
    if (pathNode == null || !pathNode.isTextual() || pathNode.asText().isBlank()) throw new IllegalArgumentException("SDK config requires path");
    String path = pathNode.asText();
    if (!path.startsWith("/") || path.contains("..") || path.contains("\\") || path.matches(".*[\\r\\n].*")) throw new IllegalArgumentException("SDK path is invalid");
    String url = connection.getBaseUrl().replaceAll("/$", "") + path;
    Map<String, String> headers = new LinkedHashMap<>();
    JsonNode configuredHeaders = config.get("headers");
    if (configuredHeaders != null && configuredHeaders.isObject()) configuredHeaders.fields().forEachRemaining(entry -> {
      String name = entry.getKey();
      if (!name.matches("[A-Za-z][A-Za-z0-9-]{0,99}") || name.equalsIgnoreCase("Authorization") || name.equalsIgnoreCase("Cookie") || !entry.getValue().isValueNode()) throw new IllegalArgumentException("SDK header is not allowed");
      headers.put(name, entry.getValue().asText());
    });
    if (parameters != null) parameters.forEach((key, value) -> { if (!key.matches("[A-Za-z_][A-Za-z0-9_.-]{0,99}") || value == null) throw new IllegalArgumentException("SDK parameter is invalid"); });
    String query = parameters == null ? "" : parameters.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(String.valueOf(e.getValue()), StandardCharsets.UTF_8)).reduce((a, b) -> a + "&" + b).orElse("");
    if (!query.isBlank()) url += "?" + query;
    applyAuthentication(connection, headers);
    return http.requestControlled("GET", url, headers, null, Object.class).cast(Object.class);
  }

  private void applyAuthentication(RemoteConnection connection, Map<String, String> headers) {
    String authType = connection.getAuthType() == null ? "NONE" : connection.getAuthType().toUpperCase(Locale.ROOT);
    if ("NONE".equals(authType)) return;
    String secret = secrets.resolve(connection);
    if ("BEARER".equals(authType)) headers.put("Authorization", "Bearer " + secret);
    else if ("API_KEY".equals(authType)) headers.put(connection.getAuthHeader() == null || connection.getAuthHeader().isBlank() ? "X-API-Key" : connection.getAuthHeader(), secret);
    else throw new IllegalArgumentException("Unsupported remote authentication type");
  }
}
