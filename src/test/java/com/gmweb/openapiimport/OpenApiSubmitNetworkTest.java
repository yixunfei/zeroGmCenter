package com.gmweb.openapiimport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionForm;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.model.Game;
import com.gmweb.model.RemoteConnection;
import com.gmweb.model.User;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.routing.DatasetBindingRepository;
import com.gmweb.routing.DatasetRepository;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * H03-OPENAPI-IMPORT-SUBMIT-D02（N17）：真实受控 metadata 网络。不 Mock DataAccessService，
 * 远端为 MockWebServer；断言 B/A1/A2 路径的 metadata 读取恰一次（NETWORK-01 的真实链路
 * 回归——saveBindingWithMetadata 复用 submit 已获取的 metadata，不触发第二次远端请求）。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:openapiSubmitNet;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false"
})
@AutoConfigureMockMvc(print = org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint.NONE)
class OpenApiSubmitNetworkTest {

  private static final String URI = "/api/data-platform/openapi/submit";
  private static final MockWebServer remote = new MockWebServer();

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("app.dynamic-api.allow-private", () -> "true");
    r.add("remote.retry-count", () -> "0");
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users;
  @Autowired DataSourceRepository sources;
  @Autowired RemoteConnectionRepository remotes;
  @Autowired GameRepository games;
  @Autowired DatasetRepository datasets;
  @Autowired DatasetBindingRepository bindings;
  @Autowired AuditLogRepository audits;

  @BeforeAll
  static void start() throws Exception {
    remote.start();
  }

  @AfterAll
  static void stop() throws Exception {
    remote.shutdown();
  }

  private String admin;
  private long sourceId;
  private long sourceVersion;
  private long gameId;

  @BeforeEach
  void setup() throws Exception {
    bindings.deleteAll();
    datasets.deleteAll();
    sources.deleteAll();
    remotes.deleteAll();
    games.deleteAll();
    users.deleteAll();
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    admin = login("oa-net-" + suffix);
    gameId = game("oa-net-game-" + suffix);
    long remoteId = remoteConnection("oa-net-remote-" + suffix);
    sourceId = httpSource("oa-net-http-" + suffix, remoteId);
    sourceVersion = sources.findById(sourceId).orElseThrow().getConfigVersion();
  }

  @Test
  void metadataNetworkExactlyOnceAcrossAllPaths() throws Exception {
    // ---- B：CREATE_NEW，真实链路 metadata 恰一次 ----
    remote.enqueue(playersRow());
    int beforeB = remote.getRequestCount();
    MvcResult b = submit(binding("/players"), dataset(gameId, "net-b"), "CREATE_NEW", null, null, null);
    assertThat(b.getResponse().getStatus()).as(b.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(remote.getRequestCount()).as("B 路径 metadata 恰一次").isEqualTo(beforeB + 1);
    assertThat(remote.takeRequest().getPath()).isEqualTo("/players");
    long datasetId = json.readTree(b.getResponse().getContentAsString()).path("data").path("datasetId").asLong();

    // ---- A2：EXISTING 新建第二个绑定，恰一次 ----
    remote.enqueue(playersRow());
    int beforeA2 = remote.getRequestCount();
    MvcResult a2 = submit(binding("/players", datasetId), null, "EXISTING", datasetId, null, null);
    assertThat(a2.getResponse().getStatus()).as(a2.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(remote.getRequestCount()).as("A2 路径 metadata 恰一次").isEqualTo(beforeA2 + 1);
    long bindingId = bindings.findByTenantIdAndDatasetIdOrderByIdAsc(1L, datasetId).get(0).getId();
    long version = bindings.findById(bindingId).orElseThrow().getVersion();

    // ---- A1：更新已有绑定，恰一次（NETWORK-01 回归核心）----
    remote.enqueue(playersRow());
    int beforeA1 = remote.getRequestCount();
    MvcResult a1 = submit(binding("/players", datasetId), null, "EXISTING", datasetId, bindingId, version);
    assertThat(a1.getResponse().getStatus()).as(a1.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(remote.getRequestCount()).as("A1 路径 metadata 恰一次（无第二次远端读取）")
        .isEqualTo(beforeA1 + 1);

    // 成功审计存在且不含 path/operationKey 原文
    assertThat(submittedDetails()).isNotEmpty();
    assertThat(submittedDetails()).allMatch(detail -> !detail.contains("/players")
        && !detail.contains("listPlayers"));
  }

  @Test
  void metadataNetworkFailureRejectsWithStageMetadata() throws Exception {
    remote.enqueue(new MockResponse().setResponseCode(503));
    int before = datasetsCount();
    MvcResult result = submit(binding("/players"), dataset(gameId, "net-fail"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(datasetsCount()).isEqualTo(before);
    assertThat(rejectedDetails()).anyMatch(detail -> detail.contains("\"stage\":\"metadata\""));
  }

  // ---- 夹具 ----

  private static MockResponse playersRow() {
    return new MockResponse().setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody("[{\"id\":1,\"name\":\"sample\"}]");
  }

  private static String document() {
    return "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{\"/players\":{\"get\":{"
        + "\"operationId\":\"listPlayers\",\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{"
        + "\"application/json\":{\"schema\":{\"type\":\"object\",\"properties\":{"
        + "\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{"
        + "\"id\":{\"type\":\"integer\"},\"name\":{\"type\":\"string\"}}}},"
        + "\"has_next\":{\"type\":\"boolean\"}}}}}}}}}}}";
  }

  private String binding(String object) {
    return binding(object, 1L);
  }

  private String binding(String object, long datasetId) {
    return """
        {"datasetId":%d,"dataSourceId":%d,"name":"OpenAPI players","namespace":"","object":"%s",
         "mapping":[{"logical":"id","physical":"id"},{"logical":"name","physical":"name"}],
         "fixedFilters":[],"scopeColumns":[],"distribution":"DEDICATED_OBJECT","enabled":true,"version":0,
         "httpPagination":{"itemsField":"items","hasNextField":"has_next","pageParam":"page",
           "pageSizeParam":"page_size","pageSize":10,"maxRequests":100,"maxRows":1000,
           "maxBytes":1048576,"maxDurationMs":60000}}
        """.formatted(datasetId, sourceId, object);
  }

  private String dataset(long game, String key) {
    return """
        {"gameId":%d,"key":"%s","name":"Players","version":0,"fields":[
          {"name":"id","type":"INTEGER","nullable":false},
          {"name":"name","type":"STRING","nullable":true}]}
        """.formatted(game, key);
  }

  private MvcResult submit(String binding, String dataset, String mode, Long datasetId, Long bindingId,
                           Long bindingVersion) throws Exception {
    MockMultipartFile document = new MockMultipartFile("document", "openapi.json", "application/json",
        document().getBytes(StandardCharsets.UTF_8));
    var request = multipart(URI)
        .file(document)
        .param("dataSourceId", Long.toString(sourceId))
        .param("dataSourceConfigVersion", Long.toString(sourceVersion))
        .param("operationKey", "GET /players")
        .param("operationId", "listPlayers")
        .param("datasetMode", mode)
        .param("binding", binding)
        .header("Authorization", "Bearer " + admin);
    if (dataset != null) request.param("dataset", dataset);
    if (datasetId != null) request.param("datasetId", Long.toString(datasetId));
    if (bindingId != null) request.param("bindingId", Long.toString(bindingId));
    if (bindingVersion != null) request.param("bindingVersion", Long.toString(bindingVersion));
    return mvc.perform(request).andReturn();
  }

  private int datasetsCount() {
    return (int) datasets.count();
  }

  private java.util.List<String> rejectedDetails() {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction()))
        .map(row -> row.getDetail() == null ? "" : row.getDetail())
        .toList();
  }

  private java.util.List<String> submittedDetails() {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_SUBMITTED".equals(row.getAction()))
        .map(row -> row.getDetail() == null ? "" : row.getDetail())
        .toList();
  }

  private String login(String name) throws Exception {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("openapi-test-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    user.setEnabled(true);
    users.save(user);
    String body = mvc.perform(post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("username", name, "password", "openapi-test-password"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data").path("token").asText();
  }

  private long game(String key) {
    Game game = new Game();
    game.setTenantId(1L);
    game.setGameKey(key);
    game.setName(key);
    game.setEnabled(true);
    return games.save(game).getId();
  }

  private long remoteConnection(String name) {
    RemoteConnection connection = new RemoteConnection();
    connection.setName(name);
    connection.setTenantId(1L);
    connection.setBaseUrl(remote.url("/").toString());
    connection.setEnabled(true);
    return remotes.save(connection).getId();
  }

  private long httpSource(String name, long remoteId) throws Exception {
    ConnectionSettings settings = new ConnectionSettings(
        ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, remoteId, 5);
    String body = mvc.perform(post("/api/data-platform/connections")
            .header("Authorization", "Bearer " + admin)
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(new ConnectionForm(name, "openapi submit", settings, "", true, 0))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data").path("id").asLong();
  }
}
