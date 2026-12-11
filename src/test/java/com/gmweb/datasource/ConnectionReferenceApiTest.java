package com.gmweb.datasource;

import com.fasterxml.jackson.databind.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.routing.*;
import com.gmweb.service.ServerSourceRoutes;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Delete protection and reference preview boundaries for managed connections; no external database required. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:connectionReferences;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.dynamic-api.allow-private=true"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ConnectionReferenceApiTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired TenantRepository tenants;
  @Autowired DataSourceRepository sources;
  @Autowired ZoneRepository zones;
  @Autowired DataSourceRouteRepository routes;
  @Autowired GameEnvironmentRepository environments;
  @Autowired DatasetRepository datasets;
  @Autowired DatasetBindingRepository bindings;
  private String admin;
  private String operator;
  private long gameId;

  @DynamicPropertySource
  static void key(DynamicPropertyRegistry properties) {
    byte[] key = new byte[32];
    new java.security.SecureRandom().nextBytes(key);
    properties.add("app.data-platform.encryption-key", () -> Base64.getEncoder().encodeToString(key));
  }

  @BeforeEach void setup() throws Exception {
    String suffix = UUID.randomUUID().toString();
    admin = login("ref-admin-" + suffix, "ADMIN");
    operator = login("ref-operator-" + suffix, "OPERATOR");
    Game game = new Game();
    game.setTenantId(1L);
    game.setGameKey(suffix);
    game.setName("References");
    gameId = games.save(game).getId();
  }

  @Test void unreferencedConnectionCanBeDeletedAfterVersionAndPermissionChecks() throws Exception {
    long id = connection("Free");
    JsonNode refs = references(id, admin);
    assertThat(refs.path("datasets").asLong()).isZero();
    assertThat(refs.path("bindings").asLong()).isZero();
    assertThat(refs.path("routes").asLong()).isZero();
    assertThat(refs.path("zones").asLong()).isZero();
    assertThat(refs.path("environments").asLong()).isZero();
    call(get("/api/data-platform/connections/" + id + "/references"), null, operator, 403);
    call(delete("/api/data-platform/connections/" + id).param("version", "1"), null, admin, 409);
    call(delete("/api/data-platform/connections/" + id).param("version", "0"), null, operator, 403);
    call(delete("/api/data-platform/connections/" + id).param("version", "0"), null, admin, 200);
    assertThat(sources.findById(id)).isEmpty();
    call(get("/api/data-platform/connections/" + id + "/references"), null, admin, 400);
  }

  @Test void datasetBindingsBlockDeletionWithRealCountsAndDistinctDatasets() throws Exception {
    long id = connection("Bound");
    Dataset first = dataset("players");
    Dataset second = dataset("orders");
    binding(first.getId(), id, "Players binding");
    binding(first.getId(), id, "Players fallback");
    binding(second.getId(), id, "Orders binding");
    JsonNode refs = references(id, admin);
    assertThat(refs.path("datasets").asLong()).isEqualTo(2);
    assertThat(refs.path("bindings").asLong()).isEqualTo(3);
    var blocked = perform(delete("/api/data-platform/connections/" + id).param("version", "0"), null, admin);
    assertThat(blocked.getStatus()).isEqualTo(400);
    assertThat(body(blocked)).contains("数据集").contains("数据集绑定 3");
    for (DatasetBinding binding : bindings.findByTenantIdAndDataSourceIdOrderByIdAsc(1L, id)) bindings.delete(binding);
    call(delete("/api/data-platform/connections/" + id).param("version", "0"), null, admin, 200);
    assertThat(sources.findById(id)).isEmpty();
  }

  @Test void zoneAndEnvironmentReferencesBlockDeletionEvenThoughTheZoneUiRejectsManagedSources() throws Exception {
    long id = connection("Zoned");
    Zone zone = new Zone();
    zone.setTenantId(1L);
    zone.setName("ref-zone-" + UUID.randomUUID());
    DataSourceRoute zoneRoute = zoneReference(zones.save(zone), id);
    GameEnvironment environment = new GameEnvironment();
    environment.setTenantId(1L);
    environment.setGameId(gameId);
    environment.setEnvironmentKey("ref-" + UUID.randomUUID().toString().substring(0, 8));
    environment.setName("Reference environment");
    environment.setStage("PROD");
    environment.setDataSourceId(id);
    environments.save(environment);
    JsonNode refs = references(id, admin);
    assertThat(refs.path("zones").asLong()).isEqualTo(1);
    assertThat(refs.path("environments").asLong()).isEqualTo(1);
    var blocked = perform(delete("/api/data-platform/connections/" + id).param("version", "0"), null, admin);
    assertThat(blocked.getStatus()).isEqualTo(400);
    assertThat(body(blocked)).contains("区服 1").contains("环境 1");
    routes.delete(zoneRoute);
    environments.delete(environment);
    call(delete("/api/data-platform/connections/" + id).param("version", "0"), null, admin, 200);
  }

  @Test void referencesAreTenantScoped() throws Exception {
    long id = connection("Scoped");
    Tenant other = new Tenant();
    other.setTenantKey("ref-other-" + UUID.randomUUID());
    other.setName("Other tenant");
    long otherTenant = tenants.save(other).getId();
    Zone foreign = new Zone();
    foreign.setTenantId(otherTenant);
    foreign.setName("foreign-zone-" + UUID.randomUUID());
    zoneReference(zones.save(foreign), id);
    JsonNode refs = references(id, admin);
    assertThat(refs.path("zones").asLong()).isZero();
    call(delete("/api/data-platform/connections/" + id).param("version", "0"), null, admin, 200);
  }

  private long connection(String name) throws Exception {
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.MYSQL, "localhost", 3306, "game",
        "reader", "", true, false, null, 10);
    ConnectionForm form = new ConnectionForm(name, "Reference test", settings, "reference-test-password", true, 0);
    JsonNode created = call(post("/api/data-platform/connections"), form, admin, 200);
    assertThat(created.has("password")).isFalse();
    assertThat(created.path("passwordConfigured").asBoolean()).isTrue();
    return created.path("id").asLong();
  }

  private DataSourceRoute zoneReference(Zone zone, long sourceId) {
    var route = new DataSourceRoute();
    route.setTenantId(zone.getTenantId());
    route.setZoneId(zone.getId());
    route.setDataSourceId(sourceId);
    route.setPurpose(ServerSourceRoutes.PURPOSE);
    route.setRouteKey("zone-server-binding:" + zone.getId());
    return routes.save(route);
  }

  private Dataset dataset(String key) {
    Dataset dataset = new Dataset();
    dataset.setTenantId(1L);
    dataset.setGameId(gameId);
    dataset.setKey(key + "-" + UUID.randomUUID().toString().substring(0, 8));
    dataset.setName("Reference " + key);
    dataset.setFieldsJson("[]");
    return datasets.save(dataset);
  }

  private DatasetBinding binding(long datasetId, long sourceId, String name) {
    DatasetBinding binding = new DatasetBinding();
    binding.setTenantId(1L);
    binding.setDatasetId(datasetId);
    binding.setDataSourceId(sourceId);
    binding.setName(name);
    binding.setDefinitionJson("{}");
    binding.setEnabled(true);
    return bindings.save(binding);
  }

  private JsonNode references(long id, String token) throws Exception {
    return call(get("/api/data-platform/connections/" + id + "/references"), null, token, 200);
  }

  private String login(String name, String role) throws Exception {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("reference-test-password"));
    user.setRole(role);
    user.setTenantId(1L);
    users.save(user);
    return call(post("/api/auth/login"), Map.of("username", name, "password", "reference-test-password"), null, 200)
        .path("token").asText();
  }

  private org.springframework.mock.web.MockHttpServletResponse perform(MockHttpServletRequestBuilder request, Object body, String token) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    return mvc.perform(request).andReturn().getResponse();
  }

  /** Mock responses default to ISO-8859-1; JSON bodies are UTF-8 so decode the raw bytes. */
  private String body(org.springframework.mock.web.MockHttpServletResponse response) throws Exception {
    return new String(response.getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
  }

  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    var response = perform(request, body, token);
    assertThat(response.getStatus()).as("HTTP response status: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
