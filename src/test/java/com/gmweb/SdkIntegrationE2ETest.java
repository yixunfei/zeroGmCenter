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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest @AutoConfigureMockMvc
class SdkIntegrationE2ETest {
  static final MockWebServer remote = new MockWebServer();
  @DynamicPropertySource static void props(DynamicPropertyRegistry r) { r.add("app.dynamic-api.allow-private", () -> "true"); r.add("remote.retry-count", () -> "0"); }
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder; @Autowired UserRepository users; @Autowired SdkIntegrationRepository sdks; @Autowired RemoteConnectionRepository connections;
  @BeforeAll static void start() throws Exception { remote.start(); } @AfterAll static void stop() throws Exception { remote.shutdown(); }
  @BeforeEach void reset() { sdks.deleteAll(); connections.deleteAll(); users.deleteAll(); save("admin", "ADMIN"); save("operator", "OPERATOR"); while (true) { try { if (remote.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS) == null) break; } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; } } }
  @Test void builtInHttpJsonSdkProviderExecutesConfiguredRequest() throws Exception {
    String admin = login("admin"); String operator = login("operator");
    long connection = create(admin, "remote-connections", Map.of("name", "sdk-remote", "baseUrl", base()));
    long sdk = create(admin, "sdk-integrations", Map.of("name", "game-sdk", "sdkType", "HTTP_JSON", "version", "1", "connectionId", connection, "configJson", "{\"path\":\"/sdk/player\",\"headers\":{\"X-SDK-Version\":\"1\"}}"));
    remote.enqueue(new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody("{\"player\":42}"));
    mvc.perform(post("/api/sdk-integrations/" + sdk + "/execute").header("Authorization", bearer(operator)).contentType(MediaType.APPLICATION_JSON).content("{\"playerId\":42}" )).andExpect(status().isOk());
    RecordedRequest request = remote.takeRequest(); assertThat(request.getMethod()).isEqualTo("GET"); assertThat(request.getPath()).isEqualTo("/sdk/player?playerId=42"); assertThat(request.getHeader("X-SDK-Version")).isEqualTo("1");
  }
  @Test void unknownSdkProviderIsRejectedAtConfigurationBoundary() throws Exception { String admin = login("admin"); long connection = create(admin, "remote-connections", Map.of("name", "sdk-invalid-remote", "baseUrl", base())); mvc.perform(post("/api/admin/config/sdk-integrations").header("Authorization", bearer(admin)).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("name", "invalid-sdk", "sdkType", "RUNTIME_DOWNLOAD", "connectionId", connection, "configJson", "{}")))).andExpect(status().is4xxClientError()); }
  private long create(String token,String kind,Map<String,Object> body)throws Exception{String out=mvc.perform(post("/api/admin/config/"+kind).header("Authorization",bearer(token)).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("id").asLong();} private String base(){return "http://"+remote.getHostName()+":"+remote.getPort();} private void save(String n,String r){User u=new User();u.setUsername(n);u.setPassword(encoder.encode("secret"));u.setRole(r);u.setEnabled(true);users.save(u);} private String login(String n)throws Exception{String out=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username",n,"password","secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("token").asText();} private String bearer(String t){return "Bearer "+t;}
}
