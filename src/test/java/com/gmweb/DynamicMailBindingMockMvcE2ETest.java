package com.gmweb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.User;
import com.gmweb.repo.*;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * This test verifies the production dynamic binding resolver and admin RBAC.
 */
@SpringBootTest(properties = "app.worker.scheduling.enabled=false")
@AutoConfigureMockMvc
class DynamicMailBindingMockMvcE2ETest {
  static final MockWebServer remote = new MockWebServer();
  static final MockWebServer fallback = new MockWebServer();

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.dynamic-api.allow-private", () -> "true");
    registry.add("remote.retry-count", () -> "2");
    registry.add("remote.mail-url", () -> fallback.url("/mail").toString());
    registry.add("remote.signing-secret", () -> "dynamic-e2e-secret");
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users;
  @Autowired MailRepository mails;
  @Autowired OperationTaskRepository tasks;
  @Autowired IdempotencyRecordRepository idempotency;
  @Autowired AuditLogRepository audits;
  @Autowired RemoteConnectionRepository connections;
  @Autowired ApiDefinitionRepository definitions;
  @Autowired ApiParameterRepository parameters;
  @Autowired ModuleApiBindingRepository bindings; @Autowired com.gmweb.service.OutboxWorker worker; @Autowired LifecycleCommandRepository commands;

  @BeforeAll static void startRemote() throws Exception { remote.start(); fallback.start(); }
  @AfterAll static void stopRemote() throws Exception { remote.shutdown(); fallback.shutdown(); }

  @BeforeEach
  void reset() {
    idempotency.deleteAll();
    tasks.deleteAll();
    audits.deleteAll();
    mails.deleteAll();
    bindings.deleteAll();
    parameters.deleteAll();
    definitions.deleteAll();
    connections.deleteAll();
    users.deleteAll();
    while (true) { try { if (remote.takeRequest(500, java.util.concurrent.TimeUnit.MILLISECONDS) == null) break; } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; } }
    saveUser("admin", "ADMIN");
    saveUser("operator", "OPERATOR");
    saveUser("viewer", "VIEWER");
  }

  @Test
  void publishedBindingCallsConfiguredRemoteAndPersistsTaskAudit() throws Exception {
    String operator = login("operator", "secret");
    BindingIds config = createPublishedMailBinding(operator);
    remote.enqueue(new MockResponse().setResponseCode(202).setBody("{\"accepted\":true}")
        .addHeader("Content-Type", "application/json"));

    mvc.perform(post("/api/operations/mails")
        .header("Authorization", bearer(operator))
        .header("Idempotency-Key", "dynamic-mail-1")
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"title\":\"Season reward\",\"content\":\"Welcome\",\"targetScope\":\"PLAYER\",\"playerIds\":[42],\"mailId\":\"42\",\"X-Tenant\":\"demo\"}"))
        .andExpect(status().isOk());

    assertThat(remote.getRequestCount()).isGreaterThanOrEqualTo(1);
    RecordedRequest request = remote.takeRequest();
    assertThat(request.getMethod()).isEqualTo("POST");
    assertThat(request.getPath()).isEqualTo("/v2/mails/send?mailId=42");
    assertThat(request.getBody().readUtf8()).contains("Season reward", "Welcome");
    assertThat(request.getHeader("X-Idempotency-Key")).isEqualTo("dynamic-mail-1");
    assertThat(request.getHeader("X-Signature")).isNotBlank();
    assertThat(mails.count()).isEqualTo(1);
    assertThat(tasks.count()).isEqualTo(1);
    assertThat(idempotency.count()).isEqualTo(1);
    assertThat(audits.findAll().stream().anyMatch(a -> a.getAction().contains("mails"))).isTrue();
    assertThat(config.bindingId).isPositive();
  }

  @Test
  void viewerCannotCreateOrChangeDynamicConfiguration() throws Exception {
    String viewer = login("viewer", "secret");
    mvc.perform(post("/api/admin/config/remote-connections")
        .header("Authorization", bearer(viewer)).contentType(MediaType.APPLICATION_JSON)
        .content("{\"name\":\"blocked\",\"baseUrl\":\"http://" + remote.getHostName() + ":" + remote.getPort() + "\"}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void unpublishedBindingFallsBackWithoutCallingDynamicRemote() throws Exception {
    String operator = login("operator", "secret");
    createUnpublishedMailBinding(operator);
    fallback.enqueue(new MockResponse().setBody("{\"accepted\":true}"));

    mvc.perform(post("/api/operations/mails")
        .header("Authorization", bearer(operator)).header("Idempotency-Key", "fallback-mail")
        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Fallback\",\"content\":\"Body\"}"))
        .andExpect(status().isOk());

    assertThat(remote.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
    assertThat(fallback.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)).isNotNull();
    assertThat(mails.count()).isEqualTo(1);
    assertThat(tasks.count()).isEqualTo(1);
  }

  @Test
  void emptyResponseAndGatewayErrorNeverRetryOrUseTheFallback() throws Exception {
    String operator = login("operator", "secret");
    createPublishedMailBinding(operator);
    int previousFallback = fallback.getRequestCount();
    remote.enqueue(new MockResponse().setResponseCode(204));
    remote.enqueue(new MockResponse().setResponseCode(503));
    for (String key : List.of("empty-mail", "unavailable-mail")) {
      String body = "{\"title\":\"Needs review\",\"content\":\"Body\",\"X-Tenant\":\"demo\",\"mailId\":\"42\"}";
      String outcome = mvc.perform(post("/api/operations/mails").header("Authorization", bearer(operator))
          .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
      assertThat(json.readTree(outcome).path("data").path("status").asText()).isEqualTo("MANUAL_REVIEW");
      assertThat(remote.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS).getHeader("X-Idempotency-Key"))
          .isEqualTo(key);
      assertThat(remote.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
    }
    assertThat(fallback.getRequestCount()).isEqualTo(previousFallback);
    assertThat(tasks.findAll()).extracting(com.gmweb.model.OperationTask::getStatus).containsOnly("MANUAL_REVIEW");
    assertThat(mails.findAll()).extracting(com.gmweb.model.Mail::getStatus).containsOnly("MANUAL_REVIEW");
  }

  @Test
  void sameIdempotencyKeyReturnsOriginalResultAndDoesNotCallRemoteTwice() throws Exception {
    String operator = login("operator", "secret");
    createPublishedMailBinding(operator);
    remote.enqueue(new MockResponse().setResponseCode(202).setBody("{\"accepted\":true}"));
    String body = "{\"title\":\"Once\",\"content\":\"Body\",\"X-Tenant\":\"demo\",\"mailId\":\"42\"}";

    String first = mvc.perform(post("/api/operations/mails").header("Authorization", bearer(operator))
        .header("Idempotency-Key", "same-key").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    String second = mvc.perform(post("/api/operations/mails").header("Authorization", bearer(operator))
        .header("Idempotency-Key", "same-key").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

    assertThat(json.readTree(second).path("data").path("operationId").asText())
        .isEqualTo(json.readTree(first).path("data").path("operationId").asText());
    assertThat(remote.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)).isNotNull();
    assertThat(remote.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
    assertThat(mails.count()).isEqualTo(1);
    assertThat(tasks.count()).isEqualTo(1);
  }

  private BindingIds createPublishedMailBinding(String token) throws Exception {
    BindingIds ids = createUnpublishedMailBinding(token);
    String admin = login("admin", "secret");
    String publish=mvc.perform(post("/api/admin/config/api-definitions/" + ids.apiId + "/publish")
        .header("Authorization", bearer(admin))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString(); long command=json.readTree(publish).path("data").path("id").asLong(); worker.publishDue(); assertThat(commands.findById(command).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    return ids;
  }

  private BindingIds createUnpublishedMailBinding(String token) throws Exception {
    String base = "http://" + remote.getHostName() + ":" + remote.getPort();
    String admin = login("admin", "secret");
    long connection = create(admin, "remote-connections", Map.of("name", "mail-remote", "baseUrl", base));
    long api = create(admin, "api-definitions", Map.of("name", "dynamic-mail-send", "moduleKey", "mails",
        "connectionId", connection, "method", "POST", "path", "/v2/mails/send"));
    create(admin, "api-parameters", Map.of("apiDefinitionId", api, "name", "mailId", "location", "QUERY", "required", true));
    create(admin, "api-parameters", Map.of("apiDefinitionId", api, "name", "X-Tenant", "location", "HEADER", "required", true));
    create(admin, "api-parameters", Map.of("apiDefinitionId", api, "name", "title", "location", "BODY", "required", true));
    create(admin, "api-parameters", Map.of("apiDefinitionId", api, "name", "content", "location", "BODY", "required", true));
    create(admin, "api-parameters", Map.of("apiDefinitionId", api, "name", "targetScope", "location", "BODY", "required", false));
    create(admin, "api-parameters", Map.of("apiDefinitionId", api, "name", "playerIds", "location", "BODY", "dataType", "JSON", "required", false));
    long binding = create(admin, "module-api-bindings", Map.of("moduleKey", "mails", "apiDefinitionId", api));
    return new BindingIds(connection, api, binding);
  }

  private long create(String token, String kind, Map<String, Object> body) throws Exception {
    String response = mvc.perform(post("/api/admin/config/" + kind).header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(response).path("data").path("id").asLong();
  }

  private void saveUser(String name, String role) {
    User user = new User(); user.setUsername(name); user.setPassword(encoder.encode("secret"));
    user.setRole(role); user.setEnabled(true); users.save(user);
  }

  private String login(String name, String password) throws Exception {
    String response = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("username", name, "password", password))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(response).path("data").path("token").asText();
  }

  private String bearer(String token) { return "Bearer " + token; }
  private record BindingIds(long connectionId, long apiId, long bindingId) {}
}
