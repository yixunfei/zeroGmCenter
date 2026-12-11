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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

@SpringBootTest
@AutoConfigureMockMvc
class PublishedPageDynamicApiE2ETest {
  static final MockWebServer remote = new MockWebServer();
  @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { r.add("app.dynamic-api.allow-private", () -> "true"); r.add("remote.retry-count", () -> "0"); }
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder; @Autowired UserRepository users;
  @Autowired ApiDefinitionRepository definitions; @Autowired ApiParameterRepository parameters; @Autowired ModuleApiBindingRepository bindings; @Autowired RemoteConnectionRepository connections; @Autowired PageDefinitionRepository pages; @Autowired com.gmweb.service.OutboxWorker worker; @Autowired LifecycleCommandRepository commands;
  @BeforeAll static void start() throws Exception { remote.start(); }
  @AfterAll static void stop() throws Exception { remote.shutdown(); }
  @BeforeEach void reset() { pages.deleteAll(); bindings.deleteAll(); parameters.deleteAll(); definitions.deleteAll(); connections.deleteAll(); users.deleteAll(); save("admin", "ADMIN"); save("operator", "OPERATOR"); save("viewer", "VIEWER"); }

  @Test void publishedPageLoadsConfiguredApiParametersAndRemoteData() throws Exception {
    String admin = login("admin"); String operator = login("operator");
    long connection = create(admin, "remote-connections", Map.of("name", "page-remote", "baseUrl", base()));
    long api = create(admin, "api-definitions", Map.of("name", "page-player-list", "moduleKey", "page-players", "connectionId", connection, "method", "GET", "path", "/v1/players/{region}"));
    create(admin, "api-parameters", Map.of("apiDefinitionId", api, "name", "region", "location", "PATH", "dataType", "STRING", "required", true));
    create(admin, "api-parameters", Map.of("apiDefinitionId", api, "name", "page", "location", "QUERY", "dataType", "INTEGER", "required", true));
    create(admin, "module-api-bindings", Map.of("moduleKey", "page-players", "apiDefinitionId", api));
    String apiPublish=mvc.perform(post("/api/admin/config/api-definitions/" + api + "/publish").header("Authorization", bearer(admin))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long apiCommand=json.readTree(apiPublish).path("data").path("id").asLong();worker.publishDue();assertThat(commands.findById(apiCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    String config = "{\"version\":1,\"layout\":\"single\",\"components\":[{\"id\":\"players\",\"type\":\"table\",\"title\":\"玩家\",\"dataSource\":{\"moduleKey\":\"page-players\"},\"columns\":[{\"key\":\"id\",\"label\":\"ID\"}]}]}";
    long page = create(admin, "page-definitions", Map.of("pageKey", "player-page", "moduleKey", "page-players", "name", "玩家页面", "route", "/custom/players", "configJson", config));
    String pagePublish=mvc.perform(post("/api/admin/config/page-definitions/" + page + "/publish").header("Authorization", bearer(admin))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();long pageCommand=json.readTree(pagePublish).path("data").path("id").asLong();worker.publishDue();assertThat(commands.findById(pageCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    remote.enqueue(new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody("{\"items\":[{\"id\":42}]}"));
    String pageResponse = mvc.perform(get("/api/pages/by-route").param("route", "/custom/players").header("Authorization", bearer(operator))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(json.readTree(pageResponse).path("data").path("published").asBoolean()).isTrue();
    mvc.perform(post("/api/modules/page-players/execute").header("Authorization", bearer(operator)).header("X-Idempotency-Key", "page-load-1").contentType(MediaType.APPLICATION_JSON).content("{\"parameters\":{\"region\":\"asia\",\"page\":2}}" )).andExpect(status().isOk());
    RecordedRequest request = remote.takeRequest(); assertThat(request.getMethod()).isEqualTo("GET"); assertThat(request.getPath()).isEqualTo("/v1/players/asia?page=2");
    remote.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("{\"items\":[{\"id\":42}]}"));
    var read = readModule(operator, "page-players").andReturn();
    mvc.perform(asyncDispatch(read)).andExpect(status().isOk());
    assertThat(remote.takeRequest().getPath()).isEqualTo("/v1/players/asia?page=2");
    readModule(login("viewer"), "page-players").andExpect(status().isForbidden());
    mvc.perform(put("/api/admin/config/api-definitions/" + api).header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content("{\"method\":\"POST\"}")).andExpect(status().isOk());
    readModule(operator, "page-players").andExpect(status().isBadRequest());
    assertThat(remote.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
    String republish = mvc.perform(post("/api/admin/config/page-definitions/{id}/publish", page)
        .header("Authorization", bearer(admin))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    worker.processOnce();
    var blocked = commands.findById(json.readTree(republish).path("data").path("id").asLong()).orElseThrow();
    assertThat(blocked.getStatus()).isEqualTo("FAILED");
    assertThat(blocked.getLastError()).contains("GET");
    mvc.perform(put("/api/admin/config/remote-connections/" + connection).header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}")).andExpect(status().isOk());
    mvc.perform(get("/api/pages/by-route").param("route", "/custom/players").header("Authorization", bearer(operator)))
        .andExpect(status().isOk());
    readModule(operator, "page-players").andExpect(status().isBadRequest());
    assertThat(remote.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
  }

  private org.springframework.test.web.servlet.ResultActions readModule(String token, String module) throws Exception {
    return mvc.perform(post("/api/modules/{module}/read", module).header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"parameters\":{\"region\":\"asia\",\"page\":2}}"));
  }

  @Test void invalidPageSchemaAndUnpublishedPageAreRejected() throws Exception {
    String admin = login("admin");
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin)).contentType(MediaType.APPLICATION_JSON).content("{\"pageKey\":\"bad\",\"moduleKey\":\"none\",\"name\":\"Bad\",\"route\":\"/bad\",\"configJson\":\"{not-json\"}")).andExpect(status().is4xxClientError());
    long page = create(admin, "page-definitions", Map.of("pageKey", "draft-page", "moduleKey", "none", "name", "Draft", "route", "/draft", "configJson", "{\"version\":1,\"components\":[{\"id\":\"t\",\"type\":\"text\",\"content\":\"draft\"}]}"));
    mvc.perform(get("/api/pages/by-route").param("route", "/draft").header("Authorization", bearer(login("operator")))).andExpect(status().is4xxClientError());
    assertThat(page).isPositive();
  }

  @Test void nestedPageRejectsDuplicateIdsIllegalChildrenAndExcessDepth() throws Exception {
    String admin = login("admin");
    Map<String, Object> leaf = Map.of("id", "leaf", "type", "text", "content", "Nested");
    Map<String, Object> nested = Map.of("id", "container", "type", "container", "children", List.of(leaf));
    assertThat(create(admin, "page-definitions", treeBody(List.of(nested)))).isPositive();
    rejectTree(admin, List.of(Map.of("id", "invalid-mode", "type", "container", "containerMode", "unknown", "children", List.of(leaf))));
    rejectTree(admin, List.of(Map.of("id", "invalid-split", "type", "container", "containerMode", "split",
        "splitWidth", "invalid", "children", List.of(leaf))));
    rejectTree(admin, List.of(nested, leaf));
    rejectTree(admin, List.of(Map.of("id", "invalid", "type", "text", "children", List.of(leaf))));
    Map<String, Object> deep = leaf;
    for (int layer = 0; layer < 5; layer++) {
      deep = Map.of("id", "container-" + layer, "type", "container", "children", List.of(deep));
    }
    rejectTree(admin, List.of(deep));
  }

  @Test void navigationAcceptsOnlyAStaticCustomPageOnAnActionButton() throws Exception {
    String admin = login("admin");
    for (String route : List.of("https://example.invalid", "//example.invalid", "/users", "/custom/%2e%2e/users", "/custom/player?key=x")) {
      rejectTree(admin, List.of(Map.of("id", "link", "type", "button", "dataSource", Map.of("type", "page", "pageRoute", route))));
    }
    var destination = Map.of("type", "page", "pageRoute", "/custom/game/player-history");
    rejectTree(admin, List.of(Map.of("id", "link", "type", "table", "dataSource", destination)));
    rejectTree(admin, List.of(Map.of("id", "link", "type", "button", "dataSource", Map.of(
        "type", "page", "pageRoute", "/custom/game/player-history", "params", Map.of("key", Map.of("source", "url", "key", "target"))))));
    assertThat(create(admin, "page-definitions", treeBody(List.of(Map.of(
        "id", "link", "type", "button", "dataSource", destination))))).isPositive();
  }

  @Test void formSaveRejectsCyclesAndMissingBindingSourcesBeforeResolvingModule() throws Exception {
    String admin = login("admin");
    var component = json.readTree("""
        {"id":"form","type":"form","dataSource":{"type":"module","moduleKey":"none"},"fields":[
          {"key":"amount","label":"Amount","type":"number","requiredWhen":{"field":"reason","op":"notEmpty"}},
          {"key":"reason","label":"Reason","type":"text","disabledWhen":{"field":"amount","op":"empty"}}
        ]}
        """);
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("循环依赖")));
    ((com.fasterxml.jackson.databind.node.ObjectNode) component.path("fields").get(0)).remove("requiredWhen");
    ((com.fasterxml.jackson.databind.node.ObjectNode) component.path("dataSource")).putObject("params")
        .putObject("target").put("source", "field").put("key", "missing");
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("请求参数绑定无效")));
    ((com.fasterxml.jackson.databind.node.ObjectNode) component.path("dataSource")).remove("params");
    var field = (com.fasterxml.jackson.databind.node.ObjectNode) component.path("fields").get(0);
    field.put("type", "select").putObject("remote").putObject("options").put("moduleKey", "options")
        .put("parameter", "value").put("fromField", "reason").put("path", "items").put("valueField", "id").put("labelField", "name");
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("循环依赖")));
  }

  private Map<String, Object> treeBody(List<?> components) throws Exception {
    return Map.of("pageKey", "nested", "moduleKey", "example", "name", "Nested", "route", "/custom/nested",
        "configJson", json.writeValueAsString(Map.of("version", 1, "components", components)));
  }

  @Test void formSaveRejectsInvalidNumericDefaultsBeforeResolvingModule() throws Exception {
    String admin = login("admin");
    var component = json.readTree("""
        {"id":"form","type":"form","dataSource":{"type":"module","moduleKey":"none"},"fields":[
          {"key":"price","label":"Price","type":"money","decimalPlaces":3,"defaultValue":"1.0001"}
        ]}
        """);
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("小数默认值")));
    var field = (com.fasterxml.jackson.databind.node.ObjectNode) component.path("fields").get(0);
    field.put("type", "integer").put("defaultValue", 9007199254740993L);
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("整数默认值")));
  }

  private void rejectTree(String token, List<?> components) throws Exception {
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(components))))
        .andExpect(status().isBadRequest());
  }

  @Test void formSaveRejectsChoiceValuesOutsideConfiguredOptions() throws Exception {
    String admin = login("admin");
    var component = json.readTree("""
        {"id":"form","type":"form","dataSource":{"type":"module","moduleKey":"none"},"fields":[
          {"key":"zones","label":"Zones","type":"multiSelect","options":["west","east"],"defaultValue":["other"]}
        ]}
        """);
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("多选字段默认值")));
  }

  @Test void formSaveRejectsNonexistentDatesInRangeDefaults() throws Exception {
    String admin = login("admin");
    var component = json.readTree("""
        {"id":"form","type":"form","dataSource":{"type":"module","moduleKey":"none"},"fields":[
          {"key":"period","label":"Period","type":"dateRange","rangeMode":"date",
           "defaultValue":{"from":"2025-02-29","to":"2025-03-02"}}
        ]}
        """);
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("日期范围默认值")));
  }

  @Test void formSaveRejectsAnInputThatConflictsWithABoundRowTarget() throws Exception {
    String admin = login("admin");
    var component = json.readTree("""
        {"id":"form","type":"form","dataSource":{"type":"command","commandKey":"grant","version":0,
         "params":{"accountId":{"source":"output","componentId":"players","key":"account"}}},
         "fields":[{"key":"accountId","label":"Account","type":"text"}]}
        """);
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("请求参数绑定无效")));
  }

  @Test void formSaveRejectsUnsupportedNestedAndUnexpectedDefaultFields() throws Exception {
    String admin = login("admin");
    var component = json.readTree("""
        {"id":"form","type":"form","dataSource":{"type":"module","moduleKey":"none"},"fields":[
          {"key":"items","label":"Items","type":"repeatable","maxItems":2,
           "itemFields":[{"key":"amount","label":"Amount","type":"repeatable"}]}
        ]}
        """);
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不支持或重复的子字段")));
    var field = (com.fasterxml.jackson.databind.node.ObjectNode) component.path("fields").get(0);
    ((com.fasterxml.jackson.databind.node.ObjectNode) field.path("itemFields").get(0)).put("type", "integer");
    field.putArray("defaultValue").addObject().put("unexpected", 1);
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(treeBody(List.of(component)))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("包含未知字段")));
  }
  private String base() { return "http://" + remote.getHostName() + ":" + remote.getPort(); }
  private long create(String token, String kind, Map<String,Object> body) throws Exception { String out = mvc.perform(post("/api/admin/config/" + kind).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(); return json.readTree(out).path("data").path("id").asLong(); }
  private void save(String name, String role) { User u = new User(); u.setUsername(name); u.setPassword(encoder.encode("secret")); u.setRole(role); u.setEnabled(true); users.save(u); }
  private String login(String name) throws Exception { String out = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username", name, "password", "secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(); return json.readTree(out).path("data").path("token").asText(); }
  private String bearer(String token) { return "Bearer " + token; }
}
