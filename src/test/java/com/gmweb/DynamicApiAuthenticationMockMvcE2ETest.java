package com.gmweb;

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

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class DynamicApiAuthenticationMockMvcE2ETest {
  static final MockWebServer remote = new MockWebServer();
  @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { r.add("app.dynamic-api.allow-private", () -> "true"); r.add("remote.retry-count", () -> "0"); }
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder; @Autowired UserRepository users; @Autowired SecretReferenceRepository secrets; @Autowired RemoteConnectionRepository connections;
  @Autowired ApiDefinitionRepository definitions; @Autowired ApiParameterRepository parameters; @Autowired ModuleApiBindingRepository bindings; @Autowired com.gmweb.service.OutboxWorker worker; @Autowired LifecycleCommandRepository commands;
  @BeforeAll static void start() throws Exception { remote.start(); }
  @AfterAll static void stop() throws Exception { remote.shutdown(); }
  @BeforeEach void reset() { bindings.deleteAll(); parameters.deleteAll(); definitions.deleteAll(); connections.deleteAll(); secrets.deleteAll(); users.deleteAll(); save("admin", "ADMIN"); save("operator", "OPERATOR"); while (true) { try { if (remote.takeRequest(500, java.util.concurrent.TimeUnit.MILLISECONDS) == null) break; } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; } } }

  @Test void apiKeySecretIsInjectedAndNeverReturned() throws Exception {
    String admin = login("admin"); String operator = login("operator");
    long secret = create(admin, "secret-references", Map.of("name", "api-key-secret", "provider", "ENV", "reference", "PATH"));
    long connection = create(admin, "remote-connections", Map.of("name", "api-key-remote", "baseUrl", base(), "authType", "API_KEY", "authHeader", "X-Client-Key", "secretReferenceId", secret));
    long api = setupApi(admin, connection, "key-module", "key-api");
    remote.enqueue(new MockResponse().setResponseCode(200).setBody("{\"ok\":true}").addHeader("Content-Type", "application/json"));
    execute(operator, "key-module");
    RecordedRequest request = remote.takeRequest(); assertThat(request.getHeader("X-Client-Key")).isEqualTo(System.getenv("PATH")); assertThat(request.getHeader("Authorization")).isNull();
    String listed = mvc.perform(get("/api/admin/config/secret-references").header("Authorization", bearer(admin))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(listed).contains("secretConfigured").doesNotContain("top-secret-api-key"); assertThat(api).isPositive();
  }

  @Test void bearerSecretIsInjectedAsAuthorization() throws Exception {
    String admin = login("admin"); String operator = login("operator");
    long secret = create(admin, "secret-references", Map.of("name", "bearer-secret", "provider", "ENV", "reference", "PATH"));
    long connection = create(admin, "remote-connections", Map.of("name", "bearer-remote", "baseUrl", base(), "authType", "BEARER", "secretReferenceId", secret));
    setupApi(admin, connection, "bearer-module", "bearer-api");
    remote.enqueue(new MockResponse().setResponseCode(200).setBody("{\"ok\":true}")); execute(operator, "bearer-module");
    RecordedRequest request = remote.takeRequest(); assertThat(request.getHeader("Authorization")).isEqualTo("Bearer " + System.getenv("PATH")); assertThat(request.getHeader("X-API-Key")).isNull();
  }

  @Test void missingOrDisabledSecretIsRejectedBeforeRemoteCall() throws Exception {
    String admin = login("admin"); String operator = login("operator");
    long secret = create(admin, "secret-references", Map.of("name", "disabled-secret", "provider", "ENV", "reference", "PATH", "enabled", false));
    long connection = create(admin, "remote-connections", Map.of("name", "disabled-secret-remote", "baseUrl", base(), "authType", "BEARER", "secretReferenceId", secret)); setupApi(admin, connection, "blocked-module", "blocked-api");
    mvc.perform(post("/api/modules/blocked-module/execute").header("Authorization", bearer(operator)).contentType(MediaType.APPLICATION_JSON).content("{\"parameters\":{}}" )).andExpect(status().is4xxClientError()); assertThat(remote.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
  }

  private long setupApi(String token, long connection, String module, String name) throws Exception { long api = create(token, "api-definitions", Map.of("name", name, "moduleKey", module, "connectionId", connection, "method", "GET", "path", "/secure")); create(token, "module-api-bindings", Map.of("moduleKey", module, "apiDefinitionId", api)); String publish=mvc.perform(post("/api/admin/config/api-definitions/" + api + "/publish").header("Authorization", bearer(token))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long command=json.readTree(publish).path("data").path("id").asLong();worker.publishDue();assertThat(commands.findById(command).orElseThrow().getStatus()).isEqualTo("SUCCEEDED"); return api; }
  private void execute(String token, String module) throws Exception { mvc.perform(post("/api/modules/" + module + "/execute").header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content("{\"parameters\":{}}" )).andExpect(status().isOk()); }
  private String base() { return "http://" + remote.getHostName() + ":" + remote.getPort(); }
  private long create(String token, String kind, Map<String,Object> body) throws Exception { String out = mvc.perform(post("/api/admin/config/" + kind).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(); return json.readTree(out).path("data").path("id").asLong(); }
  private void save(String name, String role) { User u = new User(); u.setUsername(name); u.setPassword(encoder.encode("secret")); u.setRole(role); u.setEnabled(true); users.save(u); }
  private String login(String name) throws Exception { String out = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username", name, "password", "secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(); return json.readTree(out).path("data").path("token").asText(); }
  private String bearer(String token) { return "Bearer " + token; }
}
