package com.gmweb.datasource;

import com.fasterxml.jackson.databind.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.sun.net.httpserver.HttpServer;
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
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Credential rotation boundaries: verify-first switching, secret hygiene and optimistic versioning. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:connectionCredentials;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.dynamic-api.allow-private=true"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ConnectionCredentialApiTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired PasswordEncoder encoder;
  @Autowired DataSourceRepository sources;
  private String admin;
  private String operator;

  @DynamicPropertySource
  static void key(DynamicPropertyRegistry properties) {
    byte[] key = new byte[32];
    new java.security.SecureRandom().nextBytes(key);
    properties.add("app.data-platform.encryption-key", () -> Base64.getEncoder().encodeToString(key));
  }

  @BeforeEach void setup() throws Exception {
    String suffix = UUID.randomUUID().toString();
    admin = login("cred-admin-" + suffix);
    operator = login("cred-operator-" + suffix, "OPERATOR");
  }

  @Test void rotationVerifiesNewPasswordBeforeSwitchingAndKeepsOldSecretOnFailure() throws Exception {
    HttpServer es = elasticsearch("reader", "rotated-secret");
    try {
      long id = connection("RotateVerify", es.getAddress().getPort(), "old-secret");
      DataSource before = sources.findById(id).orElseThrow();
      String encryptedBefore = before.getEncryptedPassword();
      // wrong password: rejected with the real reason, nothing persisted
      var rejected = perform(put(credentials(id)), new CredentialForm("wrong-password", 0), admin);
      assertThat(rejected.getStatus()).isEqualTo(400);
      assertThat(body(rejected)).contains("已保留原凭据");
      DataSource after = sources.findById(id).orElseThrow();
      assertThat(after.getEncryptedPassword()).isEqualTo(encryptedBefore);
      assertThat(after.getConfigVersion()).isZero();
      // correct password: rotated, version bumped, verified state recorded
      JsonNode rotated = call(put(credentials(id)), new CredentialForm("rotated-secret", 0), admin, 200);
      assertThat(rotated.has("password")).isFalse();
      assertThat(rotated.path("passwordConfigured").asBoolean()).isTrue();
      assertThat(rotated.path("version").asLong()).isEqualTo(1);
      DataSource current = sources.findById(id).orElseThrow();
      assertThat(current.getEncryptedPassword()).isNotEqualTo(encryptedBefore);
      assertThat(current.getLastTestSuccess()).isTrue();
      // the rotation itself is visible in the persisted check history under the new config version
      JsonNode history = call(get("/api/data-platform/connections/" + id + "/history"), null, admin, 200);
      assertThat(history.get(0).path("message").asText()).contains("凭据已轮换并验证");
      assertThat(history.get(0).path("configVersion").asLong()).isEqualTo(1);
      assertThat(history.get(0).path("success").asBoolean()).isTrue();
    } finally { es.stop(0); }
  }

  @Test void rotationWithStaleVersionIsRejectedWithoutTouchingTheSecret() throws Exception {
    HttpServer es = elasticsearch("reader", "rotated-secret");
    try {
      long id = connection("RotateVersion", es.getAddress().getPort(), "old-secret");
      String encrypted = sources.findById(id).orElseThrow().getEncryptedPassword();
      var stale = perform(put(credentials(id)), new CredentialForm("rotated-secret", 5), admin);
      assertThat(stale.getStatus()).isEqualTo(409);
      DataSource after = sources.findById(id).orElseThrow();
      assertThat(after.getEncryptedPassword()).isEqualTo(encrypted);
      assertThat(after.getConfigVersion()).isZero();
    } finally { es.stop(0); }
  }

  @Test void httpJsonConnectionsHaveNoDatabasePasswordToRotate() throws Exception {
    DataSource api = new DataSource();
    api.setTenantId(1L);
    api.setName("ApiRotate-" + UUID.randomUUID());
    api.setSourceType("MANAGED");
    api.setDatabaseType("HTTP_JSON");
    api.setConnectionOptions("{\"databaseType\":\"HTTP_JSON\",\"host\":null,\"port\":null,\"databaseName\":null,\"username\":null,\"authDatabase\":\"\",\"tls\":false,\"allowPublicKeyRetrieval\":false,\"remoteConnectionId\":null,\"timeoutSeconds\":10}");
    api.setEnabled(true);
    long id = sources.saveAndFlush(api).getId();
    var rejected = perform(put(credentials(id)), new CredentialForm("whatever", 0), admin);
    assertThat(rejected.getStatus()).isEqualTo(400);
    assertThat(body(rejected)).contains("API 鉴权");
  }

  @Test void rotationRequiresAdministratorRole() throws Exception {
    HttpServer es = elasticsearch("reader", "rotated-secret");
    try {
      long id = connection("RotateRole", es.getAddress().getPort(), "old-secret");
      call(put(credentials(id)), new CredentialForm("rotated-secret", 0), operator, 403);
      assertThat(sources.findById(id).orElseThrow().getConfigVersion()).isZero();
    } finally { es.stop(0); }
  }

  private String credentials(long id) { return "/api/data-platform/connections/" + id + "/credentials"; }

  /** Minimal in-process Elasticsearch stand-in: GET any path requires basic auth, valid credentials receive a mapping response. */
  private HttpServer elasticsearch(String username, String password) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    String expected = "Basic " + Base64.getEncoder()
        .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    server.createContext("/", exchange -> {
      try {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        boolean authorized = expected.equals(auth);
        byte[] body = authorized
            ? "{\"game\":{\"mappings\":{}}}".getBytes(StandardCharsets.UTF_8)
            : "{\"error\":{\"type\":\"security_exception\"}}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        // elasticsearch-java 8.x refuses responses without the product header.
        if (authorized) exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
        exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"fake-es\"");
        exchange.sendResponseHeaders(authorized ? 200 : 401, body.length);
        exchange.getResponseBody().write(body);
      } finally { exchange.close(); }
    });
    server.start();
    return server;
  }

  private long connection(String name, int port, String password) throws Exception {
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.ELASTICSEARCH, "127.0.0.1", port, "game",
        "reader", "", false, false, null, 10);
    ConnectionForm form = new ConnectionForm(name, "Credential test", settings, password, true, 0);
    JsonNode created = call(post("/api/data-platform/connections"), form, admin, 200);
    return created.path("id").asLong();
  }

  private String login(String name) throws Exception { return login(name, "ADMIN"); }

  private String login(String name, String role) throws Exception {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("credential-test-password"));
    user.setRole(role);
    user.setTenantId(1L);
    users.save(user);
    return call(post("/api/auth/login"), Map.of("username", name, "password", "credential-test-password"), null, 200)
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
    return json.readTree(response.getContentAsByteArray()).path("data");
  }
}
