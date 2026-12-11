package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ConnectorBinding;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.RemoteConnection;
import com.gmweb.repo.ConnectorBindingRepository;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * Connector bindings and health (roadmap 4.6 / PLUG-002).
 *
 * <p>A binding associates a connector key with a game environment and a server-side
 * endpoint. Health probing uses the same controlled client as command execution, so a
 * binding can never be pointed at an arbitrary host by a request body.
 */
@Service
public class ConnectorBindingService {
  private final ConnectorBindingRepository bindings;
  private final RemoteConnectionRepository connections;
  private final GameEnvironmentRepository environments;
  private final ScopeContextService scopes;
  private final ConnectorEndpointResolver endpoints;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public ConnectorBindingService(ConnectorBindingRepository bindings, RemoteConnectionRepository connections,
      GameEnvironmentRepository environments, ScopeContextService scopes, ConnectorEndpointResolver endpoints,
      AuditService audit, ObjectMapper mapper) {
    this.bindings = bindings;
    this.connections = connections;
    this.environments = environments;
    this.scopes = scopes;
    this.endpoints = endpoints;
    this.audit = audit;
    this.mapper = mapper;
  }

  private long tenant() {
    return TenantContext.require();
  }

  public List<ConnectorBinding> list() {
    return bindings.findByTenantIdOrderByBindingKeyAsc(tenant());
  }

  public ConnectorBinding get(long id) {
    return bindings.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Connector binding not found"));
  }

  @Transactional
  public ConnectorBinding save(Map<String, Object> body, String actor) {
    String key = Objects.toString(body.get("bindingKey"), null);
    if (key == null || !key.matches("[a-z0-9][a-z0-9._-]{0,159}"))
      throw new IllegalArgumentException("bindingKey is invalid");
    String connectorKey = Objects.toString(body.get("connectorKey"), null);
    if (connectorKey == null || !connectorKey.matches("[a-z0-9][a-z0-9._-]{0,119}"))
      throw new IllegalArgumentException("connectorKey is invalid");
    String protocol = Objects.toString(body.getOrDefault("protocol", "HTTP"), "HTTP").toUpperCase(Locale.ROOT);
    if (!Set.of("HTTP", "GRPC").contains(protocol))
      throw new IllegalArgumentException("Connector protocol must be HTTP or GRPC");
    ConnectorBinding binding = bindings.findByTenantIdAndBindingKey(tenant(), key).orElseGet(ConnectorBinding::new);
    binding.setTenantId(tenant());
    binding.setBindingKey(key);
    binding.setConnectorKey(connectorKey);
    binding.setProtocol(protocol);
    if (body.get("gameId") != null) binding.setGameId(Long.parseLong(String.valueOf(body.get("gameId"))));
    if (body.get("environmentId") != null) {
      long environmentId = Long.parseLong(String.valueOf(body.get("environmentId")));
      GameEnvironment environment = scopes.requireEnvironment(environmentId);
      binding.setEnvironmentId(environmentId);
      if (binding.getGameId() == null) binding.setGameId(environment.getGameId());
    }
    if (binding.getGameId() != null) scopes.requireGame(binding.getGameId());
    if (body.containsKey("endpointUrl")) {
      String url = Objects.toString(body.get("endpointUrl"), null);
      binding.setEndpointUrl(url);
      binding.setStatus("CONFIGURED");
    }
    if (body.get("secretReferenceId") != null)
      binding.setSecretReferenceId(Long.parseLong(String.valueOf(body.get("secretReferenceId"))));
    ConnectorBinding saved = bindings.save(binding);
    audit.record(actor, "CONNECTOR_BINDING_SAVED", key, "connector=" + connectorKey);
    return saved;
  }

  /** Probes a bound endpoint and records the outcome, without throwing on a down target. */
  @Transactional
  public Map<String, Object> health(long id, String actor) {
    ConnectorBinding binding = get(id);
    Map<String, Object> probe;
    if (binding.getEndpointUrl() == null || binding.getEndpointUrl().isBlank()) {
      probe = new LinkedHashMap<>();
      probe.put("status", "UNCONFIGURED");
    } else {
      probe = endpoints.health(new ConnectorEndpointResolver.Endpoint(binding.getEndpointUrl(),
          authorizationHeaders(binding), binding.getConnectorKey()));
    }
    binding.setHealthStatus(String.valueOf(probe.get("status")));
    binding.setLastHealthAt(Instant.now());
    bindings.save(binding);
    probe.put("bindingKey", binding.getBindingKey());
    probe.put("checkedAt", binding.getLastHealthAt().toString());
    audit.record(actor, "CONNECTOR_HEALTH_CHECKED", binding.getBindingKey(), "status=" + binding.getHealthStatus());
    return probe;
  }

  /** Invokes a connector action through its binding, with the tenant envelope attached. */
  public Map<String, Object> invoke(long id, String action, Map<String, Object> payload, String actor) {
    ConnectorBinding binding = get(id);
    if (!"ACTIVE".equals(binding.getStatus()) && !"CONFIGURED".equals(binding.getStatus()))
      throw new IllegalStateException("Connector binding is not active");
    if (binding.getEndpointUrl() == null || binding.getEndpointUrl().isBlank())
      throw new IllegalStateException("Connector binding has no endpoint");
    if (action == null || !action.matches("[A-Za-z0-9._/-]{1,120}"))
      throw new IllegalArgumentException("Connector action is invalid");
    ConnectorEndpointResolver.Endpoint endpoint = new ConnectorEndpointResolver.Endpoint(
        binding.getEndpointUrl().replaceAll("/+$", "") + "/" + action.replaceAll("^/+", ""),
        authorizationHeaders(binding), binding.getConnectorKey());
    Map<String, Object> envelope = new LinkedHashMap<>();
    envelope.put("connectorKey", binding.getConnectorKey());
    envelope.put("bindingKey", binding.getBindingKey());
    envelope.put("tenantId", tenant());
    envelope.put("gameId", binding.getGameId());
    envelope.put("environmentId", binding.getEnvironmentId());
    envelope.put("action", action);
    envelope.put("actor", actor);
    envelope.put("payload", payload == null ? Map.of() : payload);
    audit.record(actor, "CONNECTOR_INVOKED", binding.getBindingKey(), "action=" + action);
    return endpoints.post(endpoint, envelope, "connector:" + binding.getBindingKey() + ":" + UUID.randomUUID(),
        Map.class);
  }

  private Map<String, String> authorizationHeaders(ConnectorBinding binding) {
    if (binding.getSecretReferenceId() == null) return Map.of();
    RemoteConnection connection = connections.findByTenantIdOrderByIdAsc(tenant()).stream()
        .filter(candidate -> binding.getSecretReferenceId().equals(candidate.getSecretReferenceId()))
        .findFirst().orElse(null);
    Map<String, String> headers = new LinkedHashMap<>();
    if (connection != null) headers.put("X-Connector-Reference", String.valueOf(connection.getId()));
    return headers;
  }
}
