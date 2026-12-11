package com.gmweb.datasource;

import com.fasterxml.jackson.databind.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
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

/** Persistent check-history boundaries: delete cleanup, retention cap and config-version visibility; no external database required. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:connectionChecks;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.dynamic-api.allow-private=true"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ConnectionCheckHistoryTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired PasswordEncoder encoder;
  @Autowired DataSourceRepository sources;
  @Autowired ConnectionCheckRepository checks;
  @Autowired DataAccessService access;
  private String admin;

  @DynamicPropertySource
  static void key(DynamicPropertyRegistry properties) {
    byte[] key = new byte[32];
    new java.security.SecureRandom().nextBytes(key);
    properties.add("app.data-platform.encryption-key", () -> Base64.getEncoder().encodeToString(key));
  }

  @BeforeEach void setup() throws Exception {
    String suffix = UUID.randomUUID().toString();
    admin = login("check-admin-" + suffix);
  }

  @Test void deletingConnectionRemovesItsCheckHistory() throws Exception {
    long id = connection("HistoryCleanup");
    insertChecks(id, 1, 3);
    assertThat(checks.countByTenantIdAndDataSourceId(1L, id)).isEqualTo(3);
    call(delete("/api/data-platform/connections/" + id).param("version", "0"), null, admin, 200);
    assertThat(sources.findById(id)).isEmpty();
    assertThat(checks.countByTenantIdAndDataSourceId(1L, id)).isZero();
    call(get("/api/data-platform/connections/" + id + "/history"), null, admin, 400);
  }

  @Test void trimmingKeepsOnlyTheLatestFiftyEntriesPerConnection() {
    long sourceId = -1;
    List<Long> ids = insertChecks(sourceId, 1, 55);
    assertThat(checks.countByTenantIdAndDataSourceId(1L, sourceId)).isEqualTo(55);
    checks.trimToRetention(1L, sourceId);
    assertThat(checks.countByTenantIdAndDataSourceId(1L, sourceId)).isEqualTo(50);
    for (int i = 0; i < 5; i++) assertThat(checks.findById(ids.get(i))).isEmpty();
    for (int i = 5; i < 55; i++) assertThat(checks.findById(ids.get(i))).isPresent();
    checks.deleteByTenantIdAndDataSourceId(1L, sourceId);
  }

  @Test void trimmingBelowTheCapKeepsAllEntries() {
    long sourceId = -2;
    insertChecks(sourceId, 1, 10);
    checks.trimToRetention(1L, sourceId);
    assertThat(checks.countByTenantIdAndDataSourceId(1L, sourceId)).isEqualTo(10);
    checks.deleteByTenantIdAndDataSourceId(1L, sourceId);
  }

  @Test void recordedChecksAreTrimmedThroughTheProbePath() throws Exception {
    long id = connection("ProbeTrim");
    List<Long> existing = insertChecks(id, 1, 50);
    // A failing probe still records a check; the recorder must trim back to the retention cap.
    call(post("/api/data-platform/connections/" + id + "/test"), null, admin, 200);
    assertThat(checks.countByTenantIdAndDataSourceId(1L, id)).isEqualTo(50);
    List<ConnectionCheck> remaining = checks.findTop50ByTenantIdAndDataSourceIdOrderByIdDesc(1L, id);
    assertThat(remaining).hasSize(50);
    long newest = remaining.get(0).getId();
    assertThat(existing).doesNotContain(newest);
    assertThat(existing.stream().filter(old -> remaining.stream().anyMatch(check -> check.getId().equals(old))).count()).isEqualTo(49);
    call(delete("/api/data-platform/connections/" + id).param("version", "0"), null, admin, 200);
  }

  @Test void historyReturnsLatestTwentyWithConfigVersionAndOrdering() throws Exception {
    long id = connection("HistoryView");
    insertChecks(id, 7, 25);
    JsonNode history = call(get("/api/data-platform/connections/" + id + "/history"), null, admin, 200);
    assertThat(history).hasSize(20);
    assertThat(history.get(0).path("configVersion").asLong()).isEqualTo(7);
    assertThat(history.get(0).path("verification").asText()).isEqualTo("ENDPOINT");
    assertThat(history.get(0).path("id").asLong())
        .isGreaterThan(history.get(19).path("id").asLong());
    call(delete("/api/data-platform/connections/" + id).param("version", "0"), null, admin, 200);
  }

  private List<Long> insertChecks(long sourceId, int configVersion, int count) {
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      ConnectionCheck check = new ConnectionCheck();
      check.setTenantId(1L);
      check.setDataSourceId(sourceId);
      check.setConfigVersion(configVersion);
      check.setSuccess(true);
      check.setVerification("ENDPOINT");
      check.setMessage("history test");
      check.setLatencyMs(1);
      ids.add(checks.save(check).getId());
    }
    return ids;
  }

  private long connection(String name) throws Exception {
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.MYSQL, "localhost", 1, "game",
        "reader", "", true, false, null, 10);
    ConnectionForm form = new ConnectionForm(name, "History test", settings, "history-test-password", true, 0);
    JsonNode created = call(post("/api/data-platform/connections"), form, admin, 200);
    return created.path("id").asLong();
  }

  private String login(String name) throws Exception {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("history-test-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    users.save(user);
    return call(post("/api/auth/login"), Map.of("username", name, "password", "history-test-password"), null, 200)
        .path("token").asText();
  }

  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andReturn().getResponse();
    assertThat(response.getStatus()).as("HTTP response status: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
