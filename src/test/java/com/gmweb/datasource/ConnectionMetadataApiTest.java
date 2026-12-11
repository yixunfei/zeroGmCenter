package com.gmweb.datasource;

import com.fasterxml.jackson.databind.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.routing.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
import com.sun.net.httpserver.HttpServer;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Metadata sync diff boundaries: on-demand only, live-source comparison, real failure states. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:connectionMetadata;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.dynamic-api.allow-private=true"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ConnectionMetadataApiTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired PasswordEncoder encoder;
  @Autowired GameRepository games;
  @Autowired DataSourceRepository sources;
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
    admin = login("meta-admin-" + suffix);
    operator = login("meta-operator-" + suffix, "OPERATOR");
    Game game = new Game();
    game.setTenantId(1L);
    game.setGameKey(suffix);
    game.setName("Metadata");
    gameId = games.save(game).getId();
  }

  @Test void connectionsWithoutBindingsReportAnEmptyDiff() throws Exception {
    long id = connection("MetaEmpty");
    JsonNode view = call(get("/api/data-platform/connections/" + id + "/metadata-diff"), null, admin, 200);
    assertThat(view.path("bindings").isArray()).isTrue();
    assertThat(view.path("bindings").size()).isZero();
  }

  @Test void diffComparesBindingsAgainstTheLiveSourceFields() throws Exception {
    HttpServer es = elasticsearch("{\"game\":{\"mappings\":{\"properties\":{"
        + "\"name\":{\"type\":\"keyword\"},"
        + "\"balance\":{\"type\":\"double\"},"
        + "\"game_key\":{\"type\":\"keyword\"}}}}}");
    try {
      long id = connection("MetaLive", es.getAddress().getPort());
      long datasetId = dataset("[{\"name\":\"player_name\",\"type\":\"STRING\",\"nullable\":true},{\"name\":\"balance\",\"type\":\"DECIMAL\",\"nullable\":true}]");
      // scope column references game_key; mapping covers name and balance -> no drift, no unmapped fields
      binding(id, datasetId, "Live binding", """
          {"datasetId":%d,"dataSourceId":%d,"name":"Live binding","namespace":"","object":"game",
           "mapping":[{"logical":"player_name","physical":"name"},{"logical":"balance","physical":"balance"}],
           "fixedFilters":[],"scopeColumns":[{"value":"GAME_KEY","field":"game_key"}],
           "distribution":"SHARED_OBJECT","enabled":true,"version":0}
          """.formatted(datasetId, id));
      JsonNode view = call(get("/api/data-platform/connections/" + id + "/metadata-diff"), null, admin, 200);
      assertThat(view.path("bindings").size()).isEqualTo(1);
      JsonNode row = view.path("bindings").get(0);
      assertThat(row.path("status").asText()).isEqualTo("OK");
      assertThat(row.path("differences").size()).isZero();
      assertThat(row.path("datasetName").asText()).isEqualTo("玩家目录");
      assertThat(row.path("object").asText()).isEqualTo("game");
    } finally { es.stop(0); }
  }

  @Test void driftedBindingsReportMissingAndUnmappedFields() throws Exception {
    // the source only still has "name": the mapped balance column is gone and a new "extra" field appeared
    HttpServer es = elasticsearch("{\"game\":{\"mappings\":{\"properties\":{"
        + "\"name\":{\"type\":\"keyword\"},"
        + "\"extra\":{\"type\":\"long\"}}}}}");
    try {
      long id = connection("MetaDrift", es.getAddress().getPort());
      long datasetId = dataset("[{\"name\":\"player_name\",\"type\":\"STRING\",\"nullable\":true},{\"name\":\"balance\",\"type\":\"DECIMAL\",\"nullable\":true}]");
      binding(id, datasetId, "Drifted binding", """
          {"datasetId":%d,"dataSourceId":%d,"name":"Drifted binding","namespace":"","object":"game",
           "mapping":[{"logical":"player_name","physical":"name"},{"logical":"balance","physical":"balance"}],
           "fixedFilters":[],"scopeColumns":[],
           "distribution":"DEDICATED_OBJECT","enabled":true,"version":0}
          """.formatted(datasetId, id));
      JsonNode view = call(get("/api/data-platform/connections/" + id + "/metadata-diff"), null, admin, 200);
      JsonNode row = view.path("bindings").get(0);
      assertThat(row.path("status").asText()).isEqualTo("DRIFTED");
      List<String> kinds = new ArrayList<>();
      row.path("differences").forEach(difference -> kinds.add(difference.path("kind").asText()));
      assertThat(kinds).containsExactlyInAnyOrder("MISSING_IN_SOURCE", "UNMAPPED_SOURCE_FIELD");
      assertThat(row.path("message").asText()).contains("不一致");
    } finally { es.stop(0); }
  }

  @Test void disabledBindingsAreSkippedAndUnreachableSourcesReportTheRealState() throws Exception {
    long id = connection("MetaDown"); // localhost:1 — nothing listens there
    long datasetId = dataset("[{\"name\":\"player_name\",\"type\":\"STRING\",\"nullable\":true}]");
    binding(id, datasetId, "Disabled binding", """
        {"datasetId":%d,"dataSourceId":%d,"name":"Disabled binding","namespace":"","object":"game",
         "mapping":[{"logical":"player_name","physical":"name"}],
         "fixedFilters":[],"scopeColumns":[],
         "distribution":"DEDICATED_OBJECT","enabled":false,"version":0}
        """.formatted(datasetId, id));
    binding(id, datasetId, "Enabled binding", """
        {"datasetId":%d,"dataSourceId":%d,"name":"Enabled binding","namespace":"","object":"game",
         "mapping":[{"logical":"player_name","physical":"name"}],
         "fixedFilters":[],"scopeColumns":[],
         "distribution":"DEDICATED_OBJECT","enabled":true,"version":0}
        """.formatted(datasetId, id));
    JsonNode view = call(get("/api/data-platform/connections/" + id + "/metadata-diff"), null, admin, 200);
    assertThat(view.path("bindings").size()).isEqualTo(1);
    JsonNode row = view.path("bindings").get(0);
    assertThat(row.path("bindingName").asText()).isEqualTo("Enabled binding");
    assertThat(row.path("status").asText()).isEqualTo("SOURCE_UNAVAILABLE");
    assertThat(row.path("message").asText()).contains("无法读取当前源字段");
  }

  @Test void diffRequiresAdministratorRole() throws Exception {
    long id = connection("MetaRole");
    call(get("/api/data-platform/connections/" + id + "/metadata-diff"), null, operator, 403);
    call(get("/api/data-platform/connections/" + id + "/metadata-diff"), null, admin, 200);
  }

  private long connection(String name) throws Exception {
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.MYSQL, "localhost", 1, "game",
        "reader", "", false, false, null, 2);
    ConnectionForm form = new ConnectionForm(name, "Metadata test", settings, "metadata-test-password", true, 0);
    return call(post("/api/data-platform/connections"), form, admin, 200).path("id").asLong();
  }

  private long connection(String name, int port) throws Exception {
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.ELASTICSEARCH, "127.0.0.1", port, "game",
        "reader", "", false, false, null, 5);
    ConnectionForm form = new ConnectionForm(name, "Metadata test", settings, "metadata-test-password", true, 0);
    return call(post("/api/data-platform/connections"), form, admin, 200).path("id").asLong();
  }

  private long dataset(String fieldsJson) {
    Dataset dataset = new Dataset();
    dataset.setTenantId(1L);
    dataset.setGameId(gameId);
    dataset.setKey("meta-" + UUID.randomUUID().toString().substring(0, 8));
    dataset.setName("玩家目录");
    dataset.setFieldsJson(fieldsJson);
    return datasets.save(dataset).getId();
  }

  private void binding(long sourceId, long datasetId, String name, String definitionJson) {
    DatasetBinding binding = new DatasetBinding();
    binding.setTenantId(1L);
    binding.setDatasetId(datasetId);
    binding.setDataSourceId(sourceId);
    binding.setName(name);
    binding.setDefinitionJson(definitionJson);
    binding.setEnabled(true);
    DatasetBinding saved = bindings.save(binding);
    // enabled flag comes from the definition JSON for this fixture; align the entity with it
    if (definitionJson.contains("\"enabled\":false")) { saved.setEnabled(false); bindings.save(saved); }
  }

  /** Minimal in-process Elasticsearch stand-in: returns a fixed mapping document for any authenticated request. */
  private HttpServer elasticsearch(String mappingJson) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try {
        byte[] body = mappingJson.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
      } finally { exchange.close(); }
    });
    server.start();
    return server;
  }

  private String login(String name) throws Exception { return login(name, "ADMIN"); }

  private String login(String name, String role) throws Exception {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("metadata-test-password"));
    user.setRole(role);
    user.setTenantId(1L);
    users.save(user);
    return call(post("/api/auth/login"), Map.of("username", name, "password", "metadata-test-password"), null, 200)
        .path("token").asText();
  }

  private org.springframework.mock.web.MockHttpServletResponse perform(MockHttpServletRequestBuilder request, Object body, String token) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    return mvc.perform(request).andReturn().getResponse();
  }

  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    var response = perform(request, body, token);
    assertThat(response.getStatus()).as("HTTP response status: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    return json.readTree(response.getContentAsByteArray()).path("data");
  }
}
