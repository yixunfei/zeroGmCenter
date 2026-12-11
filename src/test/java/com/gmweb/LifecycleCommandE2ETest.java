package com.gmweb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.OutboxWorker;
import com.gmweb.service.PageReleaseService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Black-box lifecycle command coverage: HTTP enqueue, outbox drain, and tenant-scoped command control. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:lifecycle-command-e2e;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.worker.scheduling.enabled=false"
})
@AutoConfigureMockMvc
class LifecycleCommandE2ETest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users;
  @Autowired TenantRepository tenants;
  @Autowired TeamRepository teams;
  @Autowired TeamMemberRepository teamMembers;
  @Autowired LifecycleCommandRepository commands;
  @Autowired OutboxEventRepository outbox;
  @Autowired ConfigRevisionRepository revisions;
  @Autowired PageDefinitionRepository pages;
  @Autowired TenantBrandConfigRepository brands;
  @Autowired PluginManifestRepository manifests;
  @Autowired PluginVersionRepository versions;
  @Autowired TenantPluginInstallationRepository installations;
  @Autowired PluginModuleRegistrationRepository modules;
  @Autowired PluginInstallEventRepository installEvents;
  @Autowired OutboxWorker worker;
  @Autowired PageReleaseService pageReleases;

  private long tenantA;
  private long tenantB;

  @BeforeEach
  void reset() {
    outbox.deleteAll();
    commands.deleteAll();
    installEvents.deleteAll(); modules.deleteAll(); installations.deleteAll();
    versions.deleteAll(); manifests.deleteAll();
    revisions.deleteAll(); pages.deleteAll(); brands.deleteAll();
    users.deleteAll();
    tenantA = tenants.findByTenantKey("default").orElseThrow().getId();
    Tenant other = tenants.findByTenantKey("lifecycle-b").orElseGet(() -> {
      Tenant t = new Tenant(); t.setTenantKey("lifecycle-b"); t.setName("Lifecycle B"); return tenants.save(t);
    });
    tenantB = other.getId();
    saveUser("lifecycle-a", tenantA);
    saveUser("lifecycle-b", tenantB);
  }

  @Test
  void configThemeAndPluginFlowThroughCommandsAndOutbox() throws Exception {
    String token = login("lifecycle-a");

    long page = createPage(token);
    JsonNode publish = json.readTree(mvc.perform(post("/api/admin/config/page-definitions/{id}/publish", page)
        .header("Authorization", bearer(token)).header("Idempotency-Key", "page-publish-1"))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString());
    long pageCommand = id(publish);
    drain();
    assertThat(commands.findById(pageCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");

    String theme = "{\"schemaVersion\":1,\"displayName\":\"Lifecycle A\",\"primaryColor\":\"#112233\",\"secondaryColor\":\"#334455\",\"fontFamily\":\"Inter\",\"density\":\"compact\"}";
    long revision = json.readTree(mvc.perform(put("/api/admin/tenant/branding/draft")
        .header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(theme))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data").path("revision").asLong();
    long themeCommand = id(json.readTree(mvc.perform(post("/api/admin/tenant/branding/revisions/{revision}/publish", revision)
        .header("Authorization", bearer(token)).header("Idempotency-Key", "theme-publish-1"))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()));
    drain();
    assertThat(commands.findById(themeCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    mvc.perform(get("/api/branding").header("Authorization", bearer(token))).andExpect(status().isOk());

    PluginManifest manifest = new PluginManifest(); manifest.setPluginKey("lifecycle.plugin"); manifest.setDisplayName("Lifecycle Plugin"); manifest = manifests.save(manifest);
    PluginVersion version = new PluginVersion(); version.setPluginId(manifest.getId()); version.setVersion("1.0.0");
    version.setArtifactUri("https://packages.registry.example.com/lifecycle.tgz"); version.setArtifactDigest("a".repeat(64));
    version.setManifestJson("{\"pluginKey\":\"lifecycle.plugin\",\"modules\":[{\"moduleKey\":\"lifecycle-module\",\"capability\":\"remote\"}]}");
    version.setPublished(true); versions.save(version);
    long pluginCommand = id(json.readTree(mvc.perform(post("/api/plugins/install").param("pluginKey", "lifecycle.plugin").param("version", "1.0.0")
        .header("Authorization", bearer(token)).header("Idempotency-Key", "plugin-install-1"))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()));
    drain();
    assertThat(commands.findById(pluginCommand).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    assertThat(installations.findByTenantId(tenantA)).hasSize(1);
  }

  @Test
  void idempotencyConflictAndCrossTenantCommandQueryAreRejected() throws Exception {
    String a = login("lifecycle-a"); String b = login("lifecycle-b");
    long page = createPage(a);
    String first = mvc.perform(post("/api/admin/config/page-definitions/{id}/publish", page).header("Authorization", bearer(a)).header("Idempotency-Key", "same-key"))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    long command = id(json.readTree(first));
    // Same request is replay-safe and returns the original command.
    assertThat(id(json.readTree(mvc.perform(post("/api/admin/config/page-definitions/{id}/publish", page).header("Authorization", bearer(a)).header("Idempotency-Key", "same-key"))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()))).isEqualTo(command);
    mvc.perform(post("/api/admin/config/page-definitions/{id}/canary", page).param("revision", "1").param("percent", "10")
        .header("Authorization", bearer(a)).header("Idempotency-Key", "same-key")).andExpect(status().isConflict());
    mvc.perform(get("/api/workflows/commands/{id}", command).header("Authorization", bearer(b))).andExpect(status().isBadRequest());
    mvc.perform(get("/api/workflows/commands").header("Authorization", bearer(b))).andExpect(status().isOk());
  }

  @Test
  void publishedPageKeepsItsRevisionDuringDraftEditsAndMovesRouteOnPublishAndRollback() throws Exception {
    String token = login("lifecycle-a");
    String other = login("lifecycle-b");
    long id = createPage(token);
    String config = "/api/admin/config/page-definitions/" + id;
    long first = release(token, config + "/publish", pages.findById(id).orElseThrow().getVersion());
    drain();
    releaseStatus(token, config, first, "SUCCEEDED");
    PageDefinition live = pages.findById(id).orElseThrow();
    long firstRevision = live.getActiveRevision();

    updatePage(token, config, live.getVersion(), "Draft", "/next-page");
    mvc.perform(put(config).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("version", live.getVersion(), "name", "Lost update"))))
        .andExpect(status().isConflict());
    mvc.perform(put(config).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
        .content("{\"published\":false,\"activeRevision\":1}")).andExpect(status().isBadRequest());
    expectPage(token, "/lifecycle", "lifecycle-page", firstRevision);
    mvc.perform(get("/api/pages/by-route").param("route", "/next-page").header("Authorization", bearer(token)))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/pages/by-route").param("route", "/lifecycle").header("Authorization", bearer(other)))
        .andExpect(status().isBadRequest());
    mvc.perform(get(config + "/releases/" + first).header("Authorization", bearer(other))).andExpect(status().isBadRequest());
    mvc.perform(get("/api/admin/config/page-definitions/999999/releases/" + first).header("Authorization", bearer(token)))
        .andExpect(status().isBadRequest());

    long second = release(token, config + "/publish", pages.findById(id).orElseThrow().getVersion());
    drain();
    releaseStatus(token, config, second, "SUCCEEDED");
    live = pages.findById(id).orElseThrow();
    expectPage(token, "/next-page", "Draft", live.getActiveRevision());
    mvc.perform(get("/api/pages/by-route").param("route", "/lifecycle").header("Authorization", bearer(token)))
        .andExpect(status().isBadRequest());
    mvc.perform(get(config + "/diff").param("from", String.valueOf(firstRevision))
        .param("to", String.valueOf(live.getActiveRevision())).header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.changes.route.to").value("/next-page"));

    long rollback = release(token, config + "/rollback/" + firstRevision, live.getVersion());
    drain();
    releaseStatus(token, config, rollback, "SUCCEEDED");
    long rolledBack = pages.findById(id).orElseThrow().getActiveRevision();
    assertThat(rolledBack).isGreaterThan(live.getActiveRevision());
    expectPage(token, "/lifecycle", "lifecycle-page", rolledBack);
    TenantContext.set(tenantA);
    try {
      pageReleases.publish(id, 0L, "lifecycle-a", first);
      pageReleases.rollback(id, firstRevision, 0L, "lifecycle-a", rollback);
    } finally {
      TenantContext.clear();
    }
    assertThat(pages.findById(id).orElseThrow().getActiveRevision()).isEqualTo(rolledBack);
    assertThat(revisions.findByTenantIdAndResourceKindAndResourceIdOrderByRevisionDesc(tenantA, "page-definitions", id)).hasSize(5);
  }

  @Test
  void queuedPublishAndRollbackRejectDraftChangesIncludingRequestsWithoutAVersion() throws Exception {
    String token = login("lifecycle-a");
    long id = createPage(token);
    String config = "/api/admin/config/page-definitions/" + id;
    long initialVersion = pages.findById(id).orElseThrow().getVersion();
    long queued = release(token, config + "/publish", null);
    updatePage(token, config, initialVersion, "Changed", "/changed");
    drain();
    releaseStatus(token, config, queued, "FAILED");
    assertThat(commands.findById(queued).orElseThrow().getFailureClass()).isEqualTo("PERMANENT");
    assertThat(pages.findById(id).orElseThrow().isPublished()).isFalse();

    long updatedVersion = pages.findById(id).orElseThrow().getVersion();
    long rollback = release(token, config + "/rollback/1", updatedVersion);
    updatePage(token, config, updatedVersion, "Newer", "/newer");
    drain();
    releaseStatus(token, config, rollback, "FAILED");
    assertThat(pages.findById(id).orElseThrow().getName()).isEqualTo("Newer");
  }

  @Test
  void legacyPageFreezesOnFirstEditAndKeepsRouteReservedWhenDisabled() throws Exception {
    String token = login("lifecycle-a");
    PageDefinition legacy = new PageDefinition();
    legacy.setTenantId(tenantA);
    legacy.setPageKey("legacy");
    legacy.setModuleKey("lifecycle-module");
    legacy.setName("Legacy published");
    legacy.setRoute("/lifecycle");
    legacy.setConfigJson("{\"version\":1,\"components\":[{\"id\":\"title\",\"type\":\"text\"}]}");
    legacy.setPublished(true);
    legacy = pages.saveAndFlush(legacy);
    String config = "/api/admin/config/page-definitions/" + legacy.getId();
    updatePage(token, config, legacy.getVersion(), "Legacy draft", "/legacy-draft");
    expectPage(token, "/lifecycle", "Legacy published", pages.findById(legacy.getId()).orElseThrow().getActiveRevision());
    mvc.perform(post(config + "/enable").param("enabled", "false").header("Authorization", bearer(token)))
        .andExpect(status().isOk());
    mvc.perform(get("/api/pages/by-route").param("route", "/lifecycle").header("Authorization", bearer(token)))
        .andExpect(status().isBadRequest());

    long contender = createPage(token);
    String contenderConfig = "/api/admin/config/page-definitions/" + contender;
    long duplicate = release(token, contenderConfig + "/publish", null);
    drain();
    releaseStatus(token, contenderConfig, duplicate, "FAILED");
    assertThat(pages.findById(contender).orElseThrow().isPublished()).isFalse();
  }

  @Test
  void reusablePageAssetsKeepOldVersionsAndRespectTenantAndTeamAccess() throws Exception {
    String token = login("lifecycle-a");
    String foreign = login("lifecycle-b");
    saveUser("asset-reader", tenantA);
    String reader = login("asset-reader");
    Team team = new Team();
    team.setTenantId(tenantA);
    team.setName("Asset readers");
    team.setTeamKey("asset-readers");
    team = teams.save(team);
    TeamMember owner = joinAssetTeam(team, "lifecycle-a");
    TeamMember member = joinAssetTeam(team, "asset-reader");
    String root = "/api/admin/page-assets";
    String original = "{\"version\":1,\"components\":[{\"id\":\"note\",\"type\":\"text\",\"content\":\"original\"}]}";
    Map<String, Object> body = Map.of("kind", "COMPONENT", "name", "Shared component", "tags", "players",
        "coverColor", "#123456", "teamId", team.getId(), "configJson", original);
    String response = mvc.perform(post(root).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(body))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    long id = id(json.readTree(response));
    String path = root + "/" + id;
    mvc.perform(get(path + "/revisions/1").header("Authorization", bearer(reader)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.configJson").value(original));
    mvc.perform(get(path + "/revisions/1").header("Authorization", bearer(foreign))).andExpect(status().isBadRequest());
    String impact = path + "/impact";
    mvc.perform(get(impact).header("Authorization", bearer(foreign))).andExpect(status().isBadRequest());
    String referenced = "{\"version\":1,\"components\":[{\"id\":\"note\",\"type\":\"text\",\"sourceAsset\":{\"id\":"
        + id + ",\"revision\":1}}]}";
    String pageResponse = mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("name", "Template placement",
            "pageKey", "asset-placement", "moduleKey", "example", "route", "/asset-placement", "configJson", referenced))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    long pageId = id(json.readTree(pageResponse));
    String page = "/api/admin/config/page-definitions/" + pageId;
    long publish = release(token, page + "/publish", null);
    drain();
    releaseStatus(token, page, publish, "SUCCEEDED");
    Map<String, Object> updated = new java.util.HashMap<>(body);
    updated.put("revision", 1);
    updated.put("configJson", original.replace("original", "updated"));
    mvc.perform(put(path).header("Authorization", bearer(reader)).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(updated))).andExpect(status().isForbidden());
    mvc.perform(put(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(updated))).andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value(2));
    mvc.perform(put(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(updated))).andExpect(status().isConflict());
    mvc.perform(get(path + "/revisions/1").header("Authorization", bearer(reader)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.configJson").value(original));
    mvc.perform(put(page).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(Map.of("configJson", referenced.replace("\"revision\":1", "\"revision\":2")))))
        .andExpect(status().isOk());
    mvc.perform(get(impact).header("Authorization", bearer(reader))).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items.length()").value(1))
        .andExpect(jsonPath("$.data.items[0].pageId").value(pageId))
        .andExpect(jsonPath("$.data.items[0].draft.references[0].revision").value(2))
        .andExpect(jsonPath("$.data.items[0].published.references[0].revision").value(1));
    mvc.perform(get(impact).param("afterPageId", String.valueOf(pageId)).header("Authorization", bearer(reader)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
    member.setEnabled(false);
    teamMembers.saveAndFlush(member);
    mvc.perform(get(path + "/revisions/2").header("Authorization", bearer(reader))).andExpect(status().isForbidden());
    mvc.perform(get(impact).header("Authorization", bearer(reader))).andExpect(status().isForbidden());
    mvc.perform(get(root).header("Authorization", bearer(reader)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
    teamMembers.delete(owner);
  }

  private TeamMember joinAssetTeam(Team team, String username) {
    TeamMember membership = new TeamMember();
    membership.setTenantId(tenantA);
    membership.setTeamId(team.getId());
    membership.setUserId(users.findByUsernameAndTenantId(username, tenantA).orElseThrow().getId());
    return teamMembers.save(membership);
  }

  @Test
  void failedCommandCanBeMovedToManualReviewAndCompensatedWithoutSleep() throws Exception {
    String token = login("lifecycle-a");
    String response = mvc.perform(post("/api/plugins/install").param("pluginKey", "../unsafe").param("version", "bad")
        .header("Authorization", bearer(token)).header("Idempotency-Key", "bad-plugin-1"))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    long command = id(json.readTree(response));
    drain();
    assertThat(commands.findById(command).orElseThrow().getStatus()).isEqualTo("FAILED");
    mvc.perform(post("/api/workflows/commands/{id}/manual-review", command).header("Authorization", bearer(token)))
        .andExpect(status().isOk());
    mvc.perform(post("/api/workflows/commands/{id}/compensate", command).header("Authorization", bearer(token)))
        .andExpect(status().isOk());
    LifecycleCommand completed = commands.findById(command).orElseThrow();
    assertThat(completed.getStatus()).isEqualTo("COMPENSATED");
    assertThat(completed.getCompensationState()).isEqualTo("COMPLETED");
  }

  private void drain() { worker.processOnce(); }

  private long release(String token, String path, Long version) throws Exception {
    var request = post(path).header("Authorization", bearer(token));
    if (version != null) request.param("version", String.valueOf(version));
    return id(json.readTree(mvc.perform(request).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()));
  }

  private void releaseStatus(String token, String config, long command, String expected) throws Exception {
    mvc.perform(get(config + "/releases/" + command).header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value(expected));
  }

  private void updatePage(String token, String config, long version, String name, String route) throws Exception {
    mvc.perform(put(config).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("version", version, "name", name, "route", route))))
        .andExpect(status().isOk());
  }

  private void expectPage(String token, String route, String name, long revision) throws Exception {
    mvc.perform(get("/api/pages/by-route").param("route", route).header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value(name))
        .andExpect(jsonPath("$.data.revision").value(revision));
  }

  private long createPage(String token) throws Exception {
    String body = json.writeValueAsString(Map.of("name", "lifecycle-page", "pageKey", "lifecycle", "moduleKey", "lifecycle-module", "route", "/lifecycle", "configJson", "{\"version\":1,\"components\":[{\"id\":\"title\",\"type\":\"text\",\"content\":\"Lifecycle\"}]}"));
    return json.readTree(mvc.perform(post("/api/admin/config/page-definitions").header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data").path("id").asLong();
  }
  private void saveUser(String name, long tenant) { User u = new User(); u.setUsername(name); u.setTenantId(tenant); u.setPassword(encoder.encode("secret")); u.setRole("ADMIN"); u.setEnabled(true); users.save(u); }
  private String login(String name) throws Exception { String out = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username", name, "password", "secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(); return json.readTree(out).path("data").path("token").asText(); }
  private long id(JsonNode n) { return n.path("data").path("id").asLong(); }
  private String bearer(String token) { return "Bearer " + token; }
}
