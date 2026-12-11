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
class DataSourcePageBindingE2ETest {
  static final MockWebServer remote = new MockWebServer();
  @DynamicPropertySource static void props(DynamicPropertyRegistry r) { r.add("app.dynamic-api.allow-private", () -> "true"); r.add("remote.retry-count", () -> "0"); }
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder; @Autowired UserRepository users; @Autowired DataSourceRepository sources; @Autowired PageDefinitionRepository pages; @Autowired RemoteConnectionRepository connections; @Autowired com.gmweb.service.OutboxWorker worker; @Autowired com.gmweb.repo.LifecycleCommandRepository commands;
  @BeforeAll static void start() throws Exception { remote.start(); } @AfterAll static void stop() throws Exception { remote.shutdown(); }
  @BeforeEach void reset() { pages.deleteAll(); sources.deleteAll(); connections.deleteAll(); users.deleteAll(); save("admin", "ADMIN"); save("operator", "OPERATOR"); }
  @Test void configuredHttpJsonDataSourceFeedsPublishedPage() throws Exception {
    String admin = login("admin"); String operator = login("operator");
    long connection = create(admin, "remote-connections", Map.of("name", "data-remote", "baseUrl", base()));
    long source = create(admin, "data-sources", Map.of("name", "players-json", "sourceType", "HTTP_JSON", "connectionId", connection, "configJson", "{\"path\":\"/players\"}"));
    String config = "{\"version\":1,\"components\":[{\"id\":\"players\",\"type\":\"table\",\"dataSource\":{\"type\":\"datasource\",\"id\":" + source + "}}]}";
    long page = create(admin, "page-definitions", Map.of("pageKey", "source-page", "moduleKey", "source-module", "name", "Source Page", "route", "/custom/source", "configJson", config));
    String publish=mvc.perform(post("/api/admin/config/page-definitions/" + page + "/publish").header("Authorization", bearer(admin))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString(); long command=json.readTree(publish).path("data").path("id").asLong(); worker.publishDue(); assertThat(commands.findById(command).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    remote.enqueue(new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody("{\"items\":[{\"id\":7}]}"));
    mvc.perform(post("/api/data-sources/" + source + "/execute").header("Authorization", bearer(operator)).contentType(MediaType.APPLICATION_JSON).content("{\"region\":\"asia\"}" )).andExpect(status().isOk());
    RecordedRequest request = remote.takeRequest(); assertThat(request.getPath()).isEqualTo("/players?region=asia"); assertThat(page).isPositive();
  }
  private long create(String token,String kind,Map<String,Object> body)throws Exception{String out=mvc.perform(post("/api/admin/config/"+kind).header("Authorization",bearer(token)).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("id").asLong();}
  private String base(){return "http://"+remote.getHostName()+":"+remote.getPort();} private void save(String n,String r){User u=new User();u.setUsername(n);u.setPassword(encoder.encode("secret"));u.setRole(r);u.setEnabled(true);users.save(u);} private String login(String n)throws Exception{String out=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username",n,"password","secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("token").asText();} private String bearer(String t){return "Bearer "+t;}
}
