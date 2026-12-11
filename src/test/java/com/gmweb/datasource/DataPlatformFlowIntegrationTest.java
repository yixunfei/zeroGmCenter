package com.gmweb.datasource;

import com.fasterxml.jackson.databind.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.Game;
import com.gmweb.model.User;
import com.gmweb.model.Zone;
import com.gmweb.repo.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.ScopePolicy.*;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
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

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:dataPlatformFlows;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.dynamic-api.allow-private=true"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "GM_DATA_PLATFORM_CONNECTIONS", matches = ".+")
class DataPlatformFlowIntegrationTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired ZoneRepository zones;
  @Autowired DataSourceRepository sources;
  @Autowired PasswordEncoder encoder;
  @Autowired FieldPolicyRepository fieldPolicies;
  @Autowired TeamRepository teams;
  @Autowired TeamMemberRepository members;
  @Autowired TenantRepository tenants;
  private String admin;
  private String operator;
  private long gameId;
  private long firstZone;
  private long secondZone;
  private long otherTenant;
  private final ScopePolicy any = new ScopePolicy(Map.of());

  @DynamicPropertySource
  static void key(DynamicPropertyRegistry properties) {
    byte[] key = new byte[32]; new java.security.SecureRandom().nextBytes(key);
    properties.add("app.data-platform.encryption-key", () -> Base64.getEncoder().encodeToString(key));
  }

  @BeforeAll
  void setup() throws Exception {
    admin = login("flow-admin", "ADMIN"); operator = login("flow-operator", "OPERATOR");
    Game game = new Game(); game.setTenantId(1L); game.setGameKey("alpha"); game.setName("Alpha");
    gameId = games.save(game).getId();
    firstZone = zone("s1"); secondZone = zone("s2");
    var tenant = new com.gmweb.model.Tenant(); tenant.setTenantKey("flow-other"); tenant.setName("Other tenant");
    otherTenant = tenants.save(tenant).getId();
  }

  static Stream<DataConnectorIntegrationTest.Fixture> databases() throws Exception {
    return DataConnectorIntegrationTest.databases();
  }

  @ParameterizedTest(name = "{0}: scoped end-to-end read, permission and lifecycle guards")
  @MethodSource("databases")
  void completesScopedWorkflow(DataConnectorIntegrationTest.Fixture fixture) throws Exception {
    String type = fixture.settings().databaseType().name();
    var form = new ConnectionForm(type, "Integration test", fixture.settings(), fixture.password(), true, 0);
    JsonNode connection = call(post("/api/data-platform/connections"), form, admin, 200);
    long sourceId = connection.path("id").asLong();
    assertThat(connection.has("password")).isFalse();
    assertThat(sources.findById(sourceId).orElseThrow().getEncryptedPassword()).doesNotContain(fixture.password());
    assertThat(call(post("/api/data-platform/connections/" + sourceId + "/test"), null, admin, 200).path("success").asBoolean()).isTrue();
    JsonNode objects = call(get("/api/data-platform/connections/" + sourceId + "/objects"), null, admin, 200);
    JsonNode object = java.util.stream.StreamSupport.stream(objects.spliterator(), false)
        .filter(item -> item.path("name").asText().equals("players")).findFirst().orElseThrow();
    String namespace = object.path("namespace").asText();
    JsonNode fields = call(get("/api/data-platform/connections/" + sourceId + "/fields")
        .param("namespace", namespace).param("object", "players"), null, admin, 200);
    Field name = json.treeToValue(java.util.stream.StreamSupport.stream(fields.spliterator(), false)
        .filter(item -> item.path("name").asText().equals("name")).findFirst().orElseThrow(), Field.class);
    long datasetId = call(post("/api/data-platform/datasets"),
        new DatasetForm(gameId, type.toLowerCase(Locale.ROOT), type + " players", List.of(name), 0), admin, 200).path("id").asLong();
    BindingForm bindingForm = new BindingForm(datasetId, sourceId, "Shared players", namespace, "players",
        List.of(new FieldMapping("name", "name")), List.of(),
        List.of(new ScopeColumn(ScopeValue.GAME_KEY, "game_key"), new ScopeColumn(ScopeValue.ZONE_NAME, "server_id")),
        Distribution.SHARED_OBJECT, true, 0, null);
    long bindingId = call(post("/api/data-platform/bindings"), bindingForm, admin, 200).path("id").asLong();
    RouteForm route = new RouteForm(datasetId, bindingId, "Default route", any, 100, true, 0);
    JsonNode routeResult = call(post("/api/data-platform/routes"), route, admin, 200);
    call(post("/api/data-platform/routes"), route, admin, 400);
    ScopePolicy oneServer = new ScopePolicy(Map.of(Dimension.ZONE, new Selector(Mode.EXACT, String.valueOf(firstZone))));
    long grantId = call(post("/api/data-platform/grants"),
        new GrantForm(datasetId, "USER", "flow-operator", oneServer), admin, 200).path("id").asLong();
    PreviewRequest read = preview(firstZone);
    JsonNode result = call(post("/api/data-platform/read/" + datasetId + "/preview"), read, operator, 200);
    assertThat(result.path("rows").size()).isEqualTo(1);
    assertThat(result.path("rows").get(0).path("name").asText()).isEqualTo("Ada");
    verifySavedQuestion(datasetId, read, type);
    call(post("/api/data-platform/read/" + datasetId + "/preview"), preview(secondZone), operator, 403);
    call(post("/api/data-platform/read/" + datasetId + "/preview"), preview(null), operator, 403);
    call(post("/api/data-platform/read/" + datasetId + "/preview"), preview(null), admin, 400);
    call(get("/api/data-platform/connections"), null, operator, 403);
    call(put("/api/admin/config/data-sources/" + sourceId), Map.of("sourceType", "HTTP_JSON"), admin, 400);
    call(post("/api/admin/config/data-sources"), Map.of("id", sourceId), admin, 400);
    call(delete("/api/data-platform/connections/" + sourceId).param("version", "0"), null, admin, 400);
    call(put("/api/data-platform/bindings/" + bindingId), bindingForm, admin, 400);
    verifyFieldPolicy(datasetId);
    verifyTenantAndGameBoundary(datasetId, bindingForm);
    call(delete("/api/data-platform/grants/" + grantId), null, admin, 200);
    call(post("/api/data-platform/read/" + datasetId + "/preview"), read, operator, 403);
    call(delete("/api/data-platform/routes/" + routeResult.path("id").asLong()).param("version", "99"), null, admin, 409);
    verifyTeamGrant(datasetId, oneServer, type);
    verifyNoServerAndCleanup(datasetId, bindingForm, routeResult.path("id").asLong(), form, sourceId);
  }

  private void verifyFieldPolicy(long datasetId) throws Exception {
    com.gmweb.model.FieldPolicy policy = new com.gmweb.model.FieldPolicy();
    policy.setTenantId(1L); policy.setResourceKind("dataset:" + datasetId); policy.setFieldName("name");
    policy.setMasked(true); policy.setMaskPattern("FULL"); policy.setSearchPermission("users:manage");
    policy = fieldPolicies.save(policy);
    JsonNode masked = call(post("/api/data-platform/read/" + datasetId + "/preview"), preview(firstZone), operator, 200);
    assertThat(masked.path("rows").get(0).path("name").asText()).isEqualTo("[REDACTED]");
    PreviewRequest query = new PreviewRequest(preview(firstZone).context(), List.of("name"),
        List.of(new Filter("name", Operator.EQ, "Ada")), List.of(), 20);
    call(post("/api/data-platform/read/" + datasetId + "/preview"), query, operator, 403);
    fieldPolicies.delete(policy);
  }

  private void verifySavedQuestion(long datasetId, PreviewRequest definition, String type) throws Exception {
    String base = "/api/data-platform/questions";
    var plan = call(post("/api/data-platform/read/" + datasetId + "/plan"), definition, operator, 200);
    assertThat(plan.path("sourceType").asText()).isEqualTo(type);
    assertThat(plan.path("enforcedConditionCount").asInt()).isEqualTo(2);
    var form = new com.gmweb.questions.QuestionContract.Form(type + " players", "Real source verification", datasetId,
        definition, com.gmweb.questions.QuestionContract.Visibility.PROJECT, null, 0);
    JsonNode question = call(post(base), form, operator, 200);
    long id = question.path("id").asLong();
    JsonNode result = call(post(base + "/" + id + "/run"), Map.of("version", question.path("version").asLong()), operator, 200);
    assertThat(result.path("rows").size()).isEqualTo(1);
    assertThat(result.path("rows").get(0).path("name").asText()).isEqualTo("Ada");
    assertThat(call(get(base + "/" + id + "/plan"), null, operator, 200).path("requiresReview").asBoolean()).isFalse();
    call(delete(base + "/" + id).param("version", "0"), null, operator, 200);
  }

  private void verifyTenantAndGameBoundary(long dataset, BindingForm binding) throws Exception {
    call(post("/api/data-platform/read/" + dataset + "/preview").header("X-Tenant", String.valueOf(otherTenant)), preview(firstZone), operator, 403);
    Game other = new Game(); other.setTenantId(1L); other.setGameKey("other-" + dataset); other.setName("Other");
    long otherGame = games.save(other).getId();
    call(post("/api/data-platform/read/" + dataset + "/preview").header("X-Game", String.valueOf(otherGame)), preview(firstZone), operator, 400);
    var source = sources.findById(binding.dataSourceId()).orElseThrow();
    source.setTenantId(otherTenant); source = sources.saveAndFlush(source);
    call(post("/api/data-platform/bindings"), binding, admin, 409);
    source.setTenantId(1L); sources.saveAndFlush(source);
  }

  private void verifyTeamGrant(long dataset, ScopePolicy scope, String type) throws Exception {
    com.gmweb.model.Team team = new com.gmweb.model.Team();
    team.setTenantId(1L); team.setGameId(gameId); team.setName(type); team.setTeamKey(type); team = teams.save(team);
    var member = new com.gmweb.model.TeamMember();
    member.setTenantId(1L); member.setTeamId(team.getId());
    member.setUserId(users.findByUsername("flow-operator").orElseThrow().getId()); members.save(member);
    long grant = call(post("/api/data-platform/grants"),
        new GrantForm(dataset, "TEAM", team.getId().toString(), scope), admin, 200).path("id").asLong();
    call(post("/api/data-platform/read/" + dataset + "/preview"), preview(firstZone), operator, 200);
    team.setEnabled(false); teams.save(team);
    call(post("/api/data-platform/read/" + dataset + "/preview"), preview(firstZone), operator, 403);
    call(delete("/api/data-platform/grants/" + grant), null, admin, 200);
  }

  private void verifyNoServerAndCleanup(long dataset, BindingForm shared, long route, ConnectionForm connection, long sourceId) throws Exception {
    BindingForm independent = new BindingForm(dataset, sourceId, "No-server mapping", shared.namespace(), shared.object(), shared.mapping(),
        List.of(new Filter("server_id", Operator.EQ, "s1")), List.of(new ScopeColumn(ScopeValue.GAME_KEY, "game_key")),
        Distribution.SHARED_OBJECT, true, 0, null);
    long otherBinding = call(post("/api/data-platform/bindings"), independent, admin, 200).path("id").asLong();
    ScopePolicy noServer = new ScopePolicy(Map.of(Dimension.ZONE, new Selector(Mode.UNSCOPED, null)));
    long override = call(post("/api/data-platform/routes"), new RouteForm(dataset, otherBinding, "No server", noServer, 10, true, 0), admin, 200).path("id").asLong();
    JsonNode result = call(post("/api/data-platform/read/" + dataset + "/preview"), preview(null), admin, 200);
    assertThat(result.path("rows").get(0).path("name").asText()).isEqualTo("Ada");
    call(delete("/api/data-platform/datasets/" + dataset).param("version", "0"), null, admin, 400);
    call(delete("/api/data-platform/bindings/" + otherBinding).param("version", "0"), null, admin, 400);
    long version = sources.findById(sourceId).orElseThrow().getConfigVersion();
    call(put("/api/data-platform/connections/" + sourceId),
        new ConnectionForm(connection.name(), "Disabled", connection.settings(), "", false, version), admin, 200);
    call(post("/api/data-platform/read/" + dataset + "/preview"), preview(null), admin, 409);
    call(put("/api/data-platform/connections/" + sourceId), connection, admin, 409);
    call(delete("/api/data-platform/routes/" + route).param("version", "0"), null, admin, 200);
    call(delete("/api/data-platform/routes/" + override).param("version", "0"), null, admin, 200);
    JsonNode mappings = call(get("/api/data-platform/datasets/" + dataset + "/bindings"), null, admin, 200);
    for (JsonNode mapping : mappings)
      call(delete("/api/data-platform/bindings/" + mapping.path("id").asLong()).param("version", "0"), null, admin, 200);
    call(delete("/api/data-platform/datasets/" + dataset).param("version", "0"), null, admin, 200);
    call(delete("/api/data-platform/connections/" + sourceId).param("version", String.valueOf(version + 1)), null, admin, 200);
  }

  private PreviewRequest preview(Long zone) {
    return new PreviewRequest(new Context(null, null, null, zone), List.of("name"), List.of(), List.of(), 20);
  }
  private long zone(String name) {
    Zone zone = new Zone(); zone.setTenantId(1L); zone.setGameId(gameId); zone.setName(name); zone.setEnabled(true);
    return zones.save(zone).getId();
  }
  private String login(String name, String role) throws Exception {
    User user = new User(); user.setUsername(name); user.setPassword(encoder.encode("flow-test-password"));
    user.setRole(role); user.setTenantId(1L); users.save(user);
    return call(post("/api/auth/login"), Map.of("username", name, "password", "flow-test-password"), null, 200).path("token").asText();
  }
  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andReturn().getResponse();
    // Do not dump secret-bearing request bodies or credentials when an assertion fails.
    assertThat(response.getStatus()).as("HTTP response status").isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
