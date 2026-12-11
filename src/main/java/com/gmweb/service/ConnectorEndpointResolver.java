package com.gmweb.service;

import com.gmweb.model.RemoteConnection;
import com.gmweb.model.SecretReference;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Resolves a command executor reference into a concrete, server-controlled destination.
 *
 * <p>A client can never supply a URL: `executorRef` must be `connection:<name>#<path>` or
 * a relative path resolved against the tenant's first enabled connection. That keeps the
 * declarative command engine from becoming an SSRF vector (roadmap 4.9 / 4.6).
 */
@Service
public class ConnectorEndpointResolver {
  private final RemoteConnectionRepository connections;
  private final SecretProvider secretProvider;
  private final RemoteHttpClient http;

  public ConnectorEndpointResolver(RemoteConnectionRepository connections,
      SecretProvider secretProvider, RemoteHttpClient http) {
    this.connections = connections;
    this.secretProvider = secretProvider;
    this.http = http;
  }

  public record Endpoint(String url, Map<String, String> headers, String connectionName) {}

  private record Destination(RemoteConnection connection, String path) {}

  public String commandStamp(long tenantId, String executorRef) {
    Destination destination = destination(tenantId, executorRef);
    return stamp(tenantId, destination, configuredSecret(tenantId, destination.connection()));
  }

  Endpoint resolveCommand(long tenantId, String executorRef, String expected) {
    Destination destination = destination(tenantId, executorRef);
    SecretReference secret = configuredSecret(tenantId, destination.connection());
    if (expected == null || !expected.equals(stamp(tenantId, destination, secret)))
      throw new IllegalArgumentException("远端连接配置已变更，请重新预览并提交");
    return build(destination, secret);
  }

  private Destination destination(long tenantId, String executorRef) {
    if (executorRef == null || executorRef.isBlank())
      throw new IllegalArgumentException("Command has no executor reference");
    String reference = executorRef.trim();
    String connectionName;
    String path;
    if (reference.startsWith("connection:")) {
      String remainder = reference.substring("connection:".length());
      int hash = remainder.indexOf('#');
      connectionName = hash < 0 ? remainder : remainder.substring(0, hash);
      path = hash < 0 ? "/" : remainder.substring(hash + 1);
    } else if (reference.startsWith("/")) {
      connectionName = null;
      path = reference;
    } else {
      throw new IllegalArgumentException("executorRef must be connection:<name>#<path> or an absolute path");
    }
    if (path.contains("..") || path.contains("\\") || path.matches(".*[\\r\\n].*"))
      throw new IllegalArgumentException("Command executor path is invalid");
    if (connectionName == null) {
      RemoteConnection single = connections.findByTenantIdOrderByIdAsc(tenantId).stream()
          .filter(RemoteConnection::isEnabled).findFirst()
          .orElseThrow(() -> new IllegalArgumentException("No enabled remote connection is configured"));
      return new Destination(single, path);
    }
    RemoteConnection connection = connections.findByTenantIdAndName(tenantId, connectionName)
        .orElseThrow(() -> new IllegalArgumentException("Command connection is not configured: " + connectionName));
    if (!connection.isEnabled()) throw new IllegalArgumentException("Command connection is disabled");
    return new Destination(connection, path);
  }

  public <T> T post(Endpoint endpoint, Object body, String idempotencyKey, Class<T> type) {
    return post(endpoint, body, idempotencyKey, type, false);
  }

  public <T> T postCommand(Endpoint endpoint, Object body, String idempotencyKey, Class<T> type) {
    return post(endpoint, body, idempotencyKey, type, true);
  }

  private <T> T post(Endpoint endpoint, Object body, String idempotencyKey, Class<T> type, boolean command) {
    Map<String, String> headers = new HashMap<>(endpoint.headers());
    headers.keySet().removeIf("X-Idempotency-Key"::equalsIgnoreCase);
    headers.put("X-Idempotency-Key", idempotencyKey);
    var request = command ? http.requestControlledOnce("POST", endpoint.url(), headers, body, type)
        : http.requestControlled("POST", endpoint.url(), headers, body, type);
    try {
      return request.block(Duration.ofSeconds(15));
    } catch (RemoteHttpClient.RemoteHttpException e) {
      if (command && (e.status >= 500 || e.status == 408 || e.status == 429))
        throw new RemoteOutcomeUnknownException("Remote call returned an indeterminate status: " + e.status, e);
      if (e.status >= 500) throw new RemoteRetryableException("Remote service returned " + e.status, e);
      throw new IllegalArgumentException("Remote service rejected the command: " + e.status);
    } catch (IllegalArgumentException e) {
      if (!command) throw e;
      throw new RemoteOutcomeUnknownException("Remote call failed without a definitive result", e);
    } catch (RuntimeException e) {
      throw new RemoteOutcomeUnknownException("Remote call failed without a definitive result", e);
    }
  }

  /** Health probe used to populate connector binding status. */
  public Map<String, Object> health(Endpoint endpoint) {
    long started = System.nanoTime();
    try {
      http.requestControlled("GET", endpoint.url(), endpoint.headers(), null, byte[].class)
          .block(Duration.ofSeconds(5));
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("status", "UP");
      result.put("latencyMs", (System.nanoTime() - started) / 1_000_000);
      return result;
    } catch (RuntimeException e) {
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("status", "DOWN");
      result.put("latencyMs", (System.nanoTime() - started) / 1_000_000);
      result.put("error", e.getClass().getSimpleName());
      return result;
    }
  }

  private SecretReference configuredSecret(long tenantId, RemoteConnection connection) {
    return connection.getSecretReferenceId() == null || "NONE".equalsIgnoreCase(String.valueOf(connection.getAuthType()))
        ? null : secretProvider.configured(tenantId, connection.getSecretReferenceId());
  }

  private static String stamp(long tenantId, Destination destination, SecretReference secret) {
    var connection = destination.connection();
    String value = tenantId + ":" + connection.getId() + ":" + connection.getVersion() + ":"
        + (secret == null ? "none" : secret.getId() + ":" + secret.getVersion()) + ":" + destination.path();
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }

  private Endpoint build(Destination destination, SecretReference configuredSecret) {
    RemoteConnection connection = destination.connection();
    String path = destination.path();
    String base = connection.getBaseUrl() == null ? "" : connection.getBaseUrl().replaceAll("/+$", "");
    String url = base + (path.startsWith("/") ? path : "/" + path);
    Map<String, String> headers = new LinkedHashMap<>();
    if (configuredSecret != null) {
      String secret = secretProvider.resolveConfigured(configuredSecret);
      String header = connection.getAuthHeader() == null || connection.getAuthHeader().isBlank()
          ? "X-API-Key" : connection.getAuthHeader();
      headers.put(header, secret);
    }
    return new Endpoint(url, headers, connection.getName());
  }
}
