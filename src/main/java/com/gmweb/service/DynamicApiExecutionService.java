package com.gmweb.service;

import com.gmweb.model.*;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.*;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Executes only published, enabled API configurations selected by an enabled module binding. */
@Service
public class DynamicApiExecutionService {
  private final ModuleApiBindingRepository bindings; private final ApiDefinitionRepository apis;
  private final ApiParameterRepository parameters; private final RemoteConnectionRepository connections;
  private final RemoteHttpClient http; private final SecretProvider secrets;
  private final com.fasterxml.jackson.databind.ObjectMapper mapper;
  public DynamicApiExecutionService(ModuleApiBindingRepository bindings, ApiDefinitionRepository apis,
      ApiParameterRepository parameters, RemoteConnectionRepository connections, RemoteHttpClient http, SecretProvider secrets,
      com.fasterxml.jackson.databind.ObjectMapper mapper) {
    this.bindings = bindings;
    this.apis = apis;
    this.parameters = parameters;
    this.connections = connections;
    this.http = http;
    this.secrets = secrets;
    this.mapper = mapper;
  }

  public Mono<Map> execute(String moduleKey, Map<String,Object> input, String idempotencyKey) {
    return execute(moduleKey, input, idempotencyKey, false);
  }

  public Mono<Map> read(String moduleKey, Map<String, Object> input) {
    return execute(moduleKey, input, null, true);
  }

  Optional<Mono<Map>> prepareDelivery(String moduleKey, Map<String, ?> input, String key) {
    long tenant = com.gmweb.security.TenantContext.get() == null ? 1L : com.gmweb.security.TenantContext.require();
    return Optional.ofNullable(resolve(tenant, moduleKey, true, ApiDefinition.Purpose.GENERAL))
        .map(target -> request(target, parameters.findByTenantIdAndApiDefinitionId(tenant, target.api().getId()),
            null, input, key, false, true));
  }

  Mono<Map> readItemCatalogue(String moduleKey, Map<String, Object> input) {
    long tenant = com.gmweb.security.TenantContext.require();
    Target target = resolve(tenant, moduleKey, true, ApiDefinition.Purpose.GAME_ITEM_CATALOGUE);
    if (target == null) throw new IllegalArgumentException("物品目录读取模块不可用");
    return request(target, input, null, true);
  }

  PreparedRead prepareReadBinding(long bindingId, Set<String> inputs) {
    return prepareReadBinding(bindingId, inputs, Set.of("gameId", "environmentId"), "角色查询", "作用域或角色参数",
        ApiDefinition.Purpose.GENERAL);
  }

  PreparedRead prepareZoneProbe(long bindingId) {
    return prepareReadBinding(bindingId, Set.of("zoneId"), Set.of("zoneId"), "区服探测", "区服参数",
        ApiDefinition.Purpose.ZONE_STATUS_PROBE);
  }

  PreparedRead preparePlayerAssets(long bindingId) {
    Set<String> scope = Set.of("tenantId", "gameId", "environmentId");
    return prepareReadBinding(bindingId, Set.of("tenantId", "gameId", "environmentId", "characterId"),
        scope, "角色资产", "作用域或角色参数", ApiDefinition.Purpose.GAME_PLAYER_ASSETS);
  }

  PreparedRead prepareItemCatalogue(long bindingId) {
    return prepareReadBinding(bindingId, Set.of("gameId", "environmentId", "q"), Set.of("gameId", "environmentId"),
        "物品目录", "作用域或搜索参数", ApiDefinition.Purpose.GAME_ITEM_CATALOGUE);
  }

  PreparedRead prepareItemGrantReceipt(long bindingId) {
    return prepareReadBinding(bindingId, Set.of("tenantId", "gameId", "environmentId", "operationId"),
        Set.of("tenantId", "gameId", "environmentId"), "发奖回执", "作用域或操作标识", ApiDefinition.Purpose.GAME_ITEM_GRANT_RECEIPT);
  }

  private PreparedRead prepareReadBinding(long bindingId, Set<String> inputs, Set<String> numeric, String label, String required,
      ApiDefinition.Purpose purpose) {
    long tenant = com.gmweb.security.TenantContext.require();
    ModuleApiBinding binding = bindings.findByTenantIdAndId(tenant, bindingId).orElse(null);
    Target target = binding == null ? null : resolveBinding(tenant, binding, true);
    boolean legacyProbe = target != null && purpose == ApiDefinition.Purpose.ZONE_STATUS_PROBE
        && target.api().getPurpose() == ApiDefinition.Purpose.GENERAL;
    if (target == null || !"GET".equalsIgnoreCase(target.api().getMethod()) || (!legacyProbe && target.api().getPurpose() != purpose))
      throw new IllegalArgumentException(label + "需要已发布且启用的 GET API 绑定");
    var fields = parameters.findByTenantIdAndApiDefinitionId(tenant, target.api().getId());
    if (!legacyProbe) validateReadParameters(inputs, numeric, label, required, target.api().getPath(), fields);
    SecretReference secret = configuredSecret(target.connection());
    return new PreparedRead(target, fields, secret, readStamp(binding, target, fields, secret));
  }

  private void validateReadParameters(Set<String> inputs, Set<String> numeric, String label, String required, String apiPath,
      List<ApiParameter> fields) {
    Set<String> available = new HashSet<>();
    for (ApiParameter field : fields) {
      boolean path = "PATH".equalsIgnoreCase(field.getLocation());
      String type = field.getDataType().toUpperCase(Locale.ROOT);
      if (inputs.contains(field.getName()) && ((path && apiPath.contains("{" + field.getName() + "}"))
          || "QUERY".equalsIgnoreCase(field.getLocation())) && ("STRING".equals(type) || (numeric.contains(field.getName())
              && Set.of("INTEGER", "LONG").contains(type)))) {
        if (!available.add(field.getName())) throw new IllegalArgumentException(label + "绑定包含重复参数");
      }
      else if (field.isRequired() && field.getDefaultValue() == null)
        throw new IllegalArgumentException(label + "绑定包含缺少默认值的额外必填参数");
    }
    if (!available.containsAll(inputs)) throw new IllegalArgumentException(label + "绑定缺少" + required);
  }

  final class PreparedRead {
    private final Target target;
    private final List<ApiParameter> parameters;
    private final SecretReference secret;
    private final String stamp;

    PreparedRead(Target target, List<ApiParameter> parameters, SecretReference secret, String stamp) {
      this.target = target; this.parameters = List.copyOf(parameters); this.secret = secret; this.stamp = stamp;
    }

    String stamp() { return stamp; }
    Mono<Map> read(Map<String, Object> values) { return request(target, parameters, secret, values, null, true); }
  }

  private String readStamp(ModuleApiBinding binding, Target target, List<ApiParameter> fields, SecretReference secret) {
    var api = target.api();
    var connection = target.connection();
    var parameters = fields.stream().sorted(Comparator.comparing(ApiParameter::getId)).map(field -> Arrays.asList(
        field.getId(), field.getName(), field.getLocation(), field.getDataType(), field.isRequired(), field.getDefaultValue())).toList();
    var facts = new ArrayList<>(List.of(binding.getId(), api.getId(), api.getMethod(), api.getPath(), connection.getId(),
        connection.getVersion(), secret == null ? List.of() : List.of(secret.getId(), secret.getVersion()), parameters));
    if (api.getPurpose() != ApiDefinition.Purpose.GENERAL) facts.add(api.getPurpose().name());
    try {
      return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
          .digest(mapper.writeValueAsBytes(facts)));
    } catch (java.security.NoSuchAlgorithmException | com.fasterxml.jackson.core.JsonProcessingException failure) {
      throw new IllegalStateException("Unable to identify read binding", failure);
    }
  }

  private Mono<Map> execute(String moduleKey, Map<String,Object> input, String idempotencyKey, boolean readOnly) {
    Map<String,Object> values = input == null ? Map.of() : input;
    long tenant = com.gmweb.security.TenantContext.get() == null ? 1L : com.gmweb.security.TenantContext.require();
    Target target = resolve(tenant, moduleKey, true, ApiDefinition.Purpose.GENERAL);
    if (target == null) {
      if (readOnly) throw new IllegalArgumentException("页面读取模块不可用");
      return Mono.empty();
    }
    return request(target, values, idempotencyKey, readOnly);
  }

  private Mono<Map> request(Target target, Map<String, Object> values, String idempotencyKey, boolean readOnly) {
    return request(target, parameters.findByTenantIdAndApiDefinitionId(target.api().getTenantId(), target.api().getId()),
        null, values, idempotencyKey, readOnly);
  }

  private Mono<Map> request(Target target, List<ApiParameter> defs, SecretReference secret, Map<String, Object> values,
      String idempotencyKey, boolean readOnly) {
    return request(target, defs, secret, values, idempotencyKey, readOnly, false);
  }

  private Mono<Map> request(Target target, List<ApiParameter> defs, SecretReference secret, Map<String, ?> values,
      String idempotencyKey, boolean readOnly, boolean delivery) {
    ApiDefinition api = target.api();
    RemoteConnection connection = target.connection();
    if (readOnly && !"GET".equalsIgnoreCase(api.getMethod()))
      throw new IllegalArgumentException("页面读取只能调用 GET 模块");
    Set<String> known = new HashSet<>(); for (ApiParameter p : defs) known.add(p.getName());
    for (String key : values.keySet()) if (!known.contains(key)) throw new IllegalArgumentException("Unknown parameter: " + key);
    Map<String,Object> query = new LinkedHashMap<>(), body = new LinkedHashMap<>();
    Map<String,String> headers = new LinkedHashMap<>();
    String path = api.getPath();
    for (ApiParameter p : defs) {
      Object value = values.containsKey(p.getName()) ? values.get(p.getName()) : parseDefault(p);
      if (value == null && p.isRequired()) throw new IllegalArgumentException(p.getName() + " is required");
      if (value == null) continue;
      value = convert(value, p.getDataType(), p.getName());
      switch (p.getLocation().toUpperCase(Locale.ROOT)) {
        case "PATH" -> {
          String segment = String.valueOf(value);
          if (segment.matches(".*[\\\\/?#%\\r\\n].*"))
            throw new IllegalArgumentException("Invalid path parameter: " + p.getName());
          path = path.replace("{" + p.getName() + "}", enc(segment).replace("+", "%20"));
        }
        case "QUERY" -> query.put(p.getName(), value);
        case "HEADER" -> headers.put(p.getName(), String.valueOf(value));
        case "BODY" -> body.put(p.getName(), value);
        default -> throw new IllegalArgumentException("Unsupported parameter location: " + p.getLocation());
      }
    }
    if (path.contains("{")) throw new IllegalArgumentException("Missing path parameter");
    String url = join(connection.getBaseUrl(), path);
    if (!query.isEmpty()) url += (url.contains("?") ? "&" : "?") + query.entrySet().stream().map(e -> enc(e.getKey()) + "=" + enc(String.valueOf(e.getValue()))).reduce((x,y)->x+"&"+y).orElse("");
    if (!delivery)
      headers.put("X-Idempotency-Key", idempotencyKey == null || idempotencyKey.isBlank() ? UUID.randomUUID().toString() : idempotencyKey);
    applyAuthentication(connection, secret, headers);
    if (delivery) {
      headers.keySet().removeIf("X-Idempotency-Key"::equalsIgnoreCase);
      headers.put("X-Idempotency-Key", idempotencyKey);
    }
    Object requestBody = body.isEmpty() ? (defs.stream().anyMatch(p -> "BODY".equalsIgnoreCase(p.getLocation())) ? Map.of() : null) : body;
    return delivery ? http.requestForDelivery(api.getMethod(), url, headers, requestBody, Map.class)
        : http.requestControlled(api.getMethod(), url, headers, requestBody, Map.class);
  }

  ApiDefinition availableModule(long tenant, String module, boolean published) {
    Target target = resolve(tenant, module, published, ApiDefinition.Purpose.GENERAL);
    return target == null ? null : target.api();
  }

  boolean availableItemCatalogue(long tenant, String module, boolean published) {
    Target target = resolve(tenant, module, published, ApiDefinition.Purpose.GAME_ITEM_CATALOGUE);
    return target != null && "GET".equalsIgnoreCase(target.api().getMethod());
  }

  private Target resolve(long tenant, String module, boolean published, ApiDefinition.Purpose purpose) {
    var candidates = bindings.findByTenantIdAndModuleKey(tenant, module).stream()
        .sorted(Comparator.comparingInt(ModuleApiBinding::getSortOrder).thenComparing(ModuleApiBinding::getId)).toList();
    for (ModuleApiBinding binding : candidates) {
      Target target = resolveBinding(tenant, binding, published);
      if (target != null && target.api().getPurpose() == purpose) return target;
    }
    return null;
  }

  private Target resolveBinding(long tenant, ModuleApiBinding binding, boolean published) {
    if (!binding.isEnabled()) return null;
    var api = apis.findByTenantIdAndId(tenant, binding.getApiDefinitionId()).orElse(null);
    if (api == null || !api.isEnabled()) return null;
    if (!published) return new Target(api, null);
    if (!api.isPublished() || api.getConnectionId() == null) return null;
    var connection = connections.findByTenantIdAndId(tenant, api.getConnectionId()).orElse(null);
    return connection != null && connection.isEnabled() ? new Target(api, connection) : null;
  }

  private record Target(ApiDefinition api, RemoteConnection connection) {}
  private SecretReference configuredSecret(RemoteConnection connection) {
    if (connection.getAuthType() == null || "NONE".equalsIgnoreCase(connection.getAuthType())) return null;
    if (connection.getSecretReferenceId() == null) throw new IllegalArgumentException("远端连接缺少凭据引用");
    return secrets.configured(connection.getTenantId(), connection.getSecretReferenceId());
  }
  private void applyAuthentication(RemoteConnection connection, SecretReference reference, Map<String,String> headers) {
    String authType = connection.getAuthType() == null ? "NONE" : connection.getAuthType().toUpperCase(Locale.ROOT);
    if ("NONE".equals(authType)) return;
    String secret = reference == null ? secrets.resolve(connection) : secrets.resolveConfigured(reference);
    switch (authType) {
      case "API_KEY" -> headers.put(connection.getAuthHeader() == null || connection.getAuthHeader().isBlank() ? "X-API-Key" : connection.getAuthHeader(), secret);
      case "BEARER" -> headers.put("Authorization", "Bearer " + secret);
      default -> throw new IllegalArgumentException("Unsupported remote authentication type");
    }
  }

  private Object parseDefault(ApiParameter p) { return p.getDefaultValue() == null ? null : p.getDefaultValue(); }
  private Object convert(Object v, String type, String name) { try { return switch(type.toUpperCase(Locale.ROOT)) { case "STRING" -> { if (!(v instanceof String) && !(v instanceof Character)) throw new Exception(); yield String.valueOf(v); } case "INTEGER", "INT" -> Integer.valueOf(String.valueOf(v)); case "LONG" -> Long.valueOf(String.valueOf(v)); case "DOUBLE", "NUMBER" -> Double.valueOf(String.valueOf(v)); case "BOOLEAN" -> { if (!(v instanceof Boolean) && !Set.of("true","false").contains(String.valueOf(v).toLowerCase())) throw new Exception(); yield Boolean.valueOf(String.valueOf(v)); } case "JSON", "OBJECT" -> { if (!(v instanceof Map || v instanceof Collection)) throw new Exception(); yield v; } default -> throw new Exception(); }; } catch (Exception e) { throw new IllegalArgumentException("Invalid " + type + " parameter: " + name); } }
  private String join(String base, String path) { return base.replaceAll("/$", "") + "/" + path.replaceFirst("^/", ""); }
  private String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
