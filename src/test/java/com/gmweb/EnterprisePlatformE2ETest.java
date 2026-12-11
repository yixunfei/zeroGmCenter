package com.gmweb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.security.TenantContext;
import com.gmweb.service.CommandWorker;
import com.gmweb.service.OutboxWorker;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Black-box coverage of the enterprise platform surface: game/environment scope, tenant
 * lifecycle, resource registry publish/rollback, declarative query, command preview and
 * worker execution, field masking, export governance and licensing (roadmap 4.1-4.10).
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:enterprise-platform-e2e;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.platform.worker.fixed-delay-ms=3600000"
})
@AutoConfigureMockMvc
class EnterprisePlatformE2ETest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users;
  @Autowired TenantRepository tenants;
  @Autowired GameRepository games;
  @Autowired GameEnvironmentRepository environments;
  @Autowired ZoneRepository zones;
  @Autowired TenantQuotaRepository quotas;
  @Autowired ResourceDefinitionRepository resources;
  @Autowired ResourceVersionRepository resourceVersions;
  @Autowired ResourceReferenceRepository resourceReferences;
  @Autowired QueryDefinitionRepository queryDefinitions;
  @Autowired SavedViewRepository savedViews;
  @Autowired CommandDefinitionRepository commandDefinitions;
  @Autowired RemoteConnectionRepository remoteConnections;
  @Autowired OperationTaskRepository tasks;
  @Autowired IdempotencyRecordRepository idempotency;
  @Autowired ExportJobRepository exportJobs;
  @Autowired JdbcTemplate jdbc;
  @Autowired FieldPolicyRepository fieldPolicies;
  @Autowired DecryptionGrantRepository decryptionGrants;
  @Autowired EntitlementRepository entitlements;
  @Autowired LicenseKeyRepository licenses;
  @Autowired UsageEventRepository usageEvents;
  @Autowired ConnectorBindingRepository connectorBindings;
  @Autowired AuditLogRepository audits;
  @Autowired OutboxEventRepository outbox;
  @Autowired WorkflowTaskRepository workflowTasks;
  @Autowired WorkflowInstanceRepository workflowInstances;
  @Autowired WorkflowDefinitionRepository workflowDefinitions;
  @Autowired LifecycleCommandRepository lifecycleCommands;
  @Autowired PluginInstallEventRepository pluginInstallEvents;
  @Autowired TenantPluginInstallationRepository pluginInstallations;
  @Autowired PluginVersionRepository pluginVersions;
  @Autowired PluginManifestRepository pluginManifests;
  @Autowired ConfigRevisionRepository configRevisions;
  @Autowired PageDefinitionRepository pages;
  @Autowired TenantBrandConfigRepository brands;
  @Autowired com.gmweb.service.MetricsService metrics;
  @Autowired MeterRegistry meters;
  @Autowired CommandWorker commandWorker;
  @Autowired OutboxWorker outboxWorker;

  private long tenantA;
  private long tenantB;

  @BeforeEach
  void reset() {
    exportJobs.deleteAll();
    queryDefinitions.deleteAll();
    savedViews.deleteAll();
    commandDefinitions.deleteAll();
    remoteConnections.deleteAll();
    idempotency.deleteAll();
    tasks.deleteAll();
    resourceReferences.deleteAll();
    resourceVersions.deleteAll();
    resources.deleteAll();
    decryptionGrants.deleteAll();
    fieldPolicies.deleteAll();
    entitlements.deleteAll();
    licenses.deleteAll();
    usageEvents.deleteAll();
    connectorBindings.deleteAll();
    jobs();
    brands.deleteAll();
    pages.deleteAll();
    configRevisions.deleteAll();
    pluginInstallEvents.deleteAll();
    pluginInstallations.deleteAll();
    pluginVersions.deleteAll();
    pluginManifests.deleteAll();
    lifecycleCommands.deleteAll();
    outbox.deleteAll();
    workflowTasks.deleteAll();
    workflowInstances.deleteAll();
    workflowDefinitions.deleteAll();
    quotas.deleteAll();
    players.deleteAll();
    environments.deleteAll();
    games.deleteAll();
    audits.deleteAll();
    users.deleteAll();
    tenantA = tenants.findByTenantKey("default").orElseThrow().getId();
    Tenant other = tenants.findByTenantKey("enterprise-b").orElseGet(() -> {
      Tenant t = new Tenant();
      t.setTenantKey("enterprise-b");
      t.setName("Enterprise B");
      return tenants.save(t);
    });
    tenantB = other.getId();
    metrics.reset(tenantA);
    metrics.reset(tenantB);
    // Restore tenants left in READ_ONLY/SUSPENDED by another test in this class.
    for (Tenant tenant : List.of(tenants.findById(tenantA).orElseThrow(), other)) {
      tenant.setLifecycleState(Tenant.STATE_ACTIVE);
      tenant.setReadOnlyReason(null);
      tenant.setSuspendedAt(null);
      tenant.setArchivedAt(null);
      tenants.save(tenant);
    }
    saveUser("ent-a", "ADMIN", tenantA);
    saveUser("ent-b", "ADMIN", tenantB);
    seedQuotas(tenantA);
    seedQuotas(tenantB);
    seedFieldPolicies(tenantA);
    seedFieldPolicies(tenantB);
    seedEntitlements(tenantA);
    seedEntitlements(tenantB);
  }

  private void jobs() {
    // Export jobs reference the query definitions removed above.
  }

  @Test
  void gameCapabilityChangesRequirePermissionOnTheirActualTargets() throws Exception {
    long allowedGame = gameForCapabilityTest("capability-allowed");
    long otherGame = gameForCapabilityTest("capability-other");
    long allowedEnvironment = environmentForCapabilityTest(allowedGame);
    long otherEnvironment = environmentForCapabilityTest(otherGame);
    saveUser("capability-editor", "ADMIN", tenantA);
    jdbc.update("""
        INSERT INTO tenant_members(tenant_id,user_id,role,enabled)
        SELECT tenant_id,id,role,TRUE FROM users WHERE tenant_id=? AND username='capability-editor'
        """, tenantA);
    jdbc.update("INSERT INTO resource_scopes(tenant_id,scope_type,scope_key,enabled) VALUES(?,'GAME',?,TRUE)",
        tenantA, Long.toString(allowedGame));
    assertThat(jdbc.update("""
        INSERT INTO member_role_assignments(tenant_member_id,role_id,scope_id,enabled)
        SELECT m.id,r.id,s.id,TRUE FROM tenant_members m JOIN users u ON u.id=m.user_id
        JOIN roles r ON r.identity_key='SYSTEM_ADMIN'
        JOIN resource_scopes s ON s.tenant_id=m.tenant_id AND s.scope_type='GAME' AND s.scope_key=?
        WHERE m.tenant_id=? AND u.username='capability-editor'
        """, Long.toString(allowedGame), tenantA)).isEqualTo(1);
    String token = bearer(login("capability-editor"));
    List<String> fields = List.of("playerLookupBindingId", "playerAssetsBindingId",
        "playerItemGrantCommandKey", "playerItemCatalogueBindingId", "playerItemGrantMaxQuantity", "playerItemGrantReceiptBindingId",
        "playerStatusCommandKey", "playerStatusReceiptBindingId",
        "playerChatCommandKey", "playerChatReceiptBindingId", "playerKickCommandKey", "playerKickReceiptBindingId");
    for (String field : fields) {
      String clear = json.writeValueAsString(Collections.singletonMap(field, null));
      mvc.perform(put("/api/admin/platform/environments/" + otherEnvironment).header("Authorization", token)
          .header("X-Game", allowedGame).contentType(MediaType.APPLICATION_JSON).content(clear)).andExpect(status().isForbidden());
      mvc.perform(put("/api/admin/platform/environments/" + allowedEnvironment).header("Authorization", token)
          .header("X-Game", allowedGame).contentType(MediaType.APPLICATION_JSON).content(clear)).andExpect(status().isOk());
    }
    mvc.perform(post("/api/admin/platform/games/" + otherGame + "/environments").header("Authorization", token)
        .header("X-Game", allowedGame).contentType(MediaType.APPLICATION_JSON)
        .content("{\"environmentKey\":\"denied\",\"stage\":\"DEV\",\"playerKickCommandKey\":null}"))
        .andExpect(status().isForbidden());

    Zone zone = new Zone();
    zone.setTenantId(tenantA);
    zone.setGameId(otherGame);
    zone.setEnvironmentId(otherEnvironment);
    zone.setName("capability-other-zone");
    zone.setLoginCommandKey("fixture.zone.login");
    String path = "/api/servers/" + zones.save(zone).getId();
    mvc.perform(put(path).header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
        .content("{\"loginCommandKey\":null}")).andExpect(status().isForbidden());
    mvc.perform(post(path + "/enable").header("Authorization", token).param("enabled", "false"))
        .andExpect(status().isForbidden());
    mvc.perform(post(path + "/maintenance-window/preview").header("Authorization", token)
        .contentType(MediaType.APPLICATION_JSON).content("{\"timeZone\":\"UTC\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(delete(path + "/maintenance-window").header("Authorization", token).param("version", "0"))
        .andExpect(status().isForbidden());
    mvc.perform(delete(path).header("Authorization", token)).andExpect(status().isForbidden());
    assertThat(zones.findById(zone.getId()).orElseThrow()).satisfies(saved -> {
      assertThat(saved.getLoginCommandKey()).isEqualTo("fixture.zone.login");
      assertThat(saved.isEnabled()).isTrue();
    });
    zones.delete(zone);
  }

  @Test
  void maintenanceWindowKeepsZoneStatusAndRequiresAnExplicitChoiceDuringClockOverlap() throws Exception {
    long game = gameForCapabilityTest("zone-calendar");
    long environment = environmentForCapabilityTest(game);
    Zone zone = new Zone();
    zone.setTenantId(tenantA);
    zone.setGameId(game);
    zone.setEnvironmentId(environment);
    zone.setName("zone-calendar-north");
    zone.setStatus("ONLINE");
    zone.setObservedStatus("ONLINE");
    zone.setObservedOnlineCount(35);
    zone.setObservedLoginOpen(true);
    zones.saveAndFlush(zone);
    String token = bearer(login("ent-a"));
    String path = "/api/servers/" + zone.getId() + "/maintenance-window";
    mvc.perform(post(path + "/preview").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
        .content("""
            {"timeZone":"America/New_York","startLocal":"2027-03-14T02:30","endLocal":"2027-03-14T04:00"}
            """)).andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(false))
        .andExpect(jsonPath("$.data.start.offsetOptions.length()").value(0));
    String repeated = """
        {"timeZone":"America/New_York","startLocal":"2027-11-07T01:45","endLocal":"2027-11-07T01:15"}
        """;
    mvc.perform(post(path + "/preview").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
        .content(repeated)).andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(false))
        .andExpect(jsonPath("$.data.start.offsetOptions[0]").value("-04:00"))
        .andExpect(jsonPath("$.data.end.offsetOptions[1]").value("-05:00"));
    assertThat(zones.findById(zone.getId()).orElseThrow().getMaintenanceStartsAt()).isNull();

    var draft = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(repeated);
    draft.put("startOffset", "-04:00").put("endOffset", "-05:00");
    String confirmation = json.writeValueAsString(Map.of("version", zone.getVersion(), "window", draft));
    mvc.perform(put(path).header("Authorization", token).contentType(MediaType.APPLICATION_JSON).content(confirmation))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.startsAt").value("2027-11-07T05:45:00Z"))
        .andExpect(jsonPath("$.data.endsAt").value("2027-11-07T06:15:00Z"));
    var saved = zones.findById(zone.getId()).orElseThrow();
    assertThat(saved.getStatus()).isEqualTo("ONLINE");
    assertThat(saved.getObservedStatus()).isEqualTo("ONLINE");
    assertThat(saved.getObservedOnlineCount()).isEqualTo(35);
    assertThat(saved.getObservedLoginOpen()).isTrue();
    mvc.perform(delete(path).header("Authorization", token).param("version", String.valueOf(zone.getVersion())))
        .andExpect(status().isConflict());
    mvc.perform(put(path).header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("version", saved.getVersion())))).andExpect(status().isBadRequest());
    mvc.perform(delete(path).header("Authorization", token).param("version", String.valueOf(saved.getVersion())))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.startsAt").doesNotExist());
    assertThat(zones.findById(zone.getId()).orElseThrow().getMaintenanceZoneId()).isNull();
  }

  @Test
  void zoneImportPreviewsBoundedMetadataAndOnlyCreatesAfterMatchingConfirmation() throws Exception {
    long game = gameForCapabilityTest("zone-import");
    long environment = environmentForCapabilityTest(game);
    String token = bearer(login("ent-a"));
    String header = "name\tregion\tcapacity\ttags\tsortOrder\n";
    String row = "zone-import-north\t北区\t500\t活动,新服\t40\n";
    String draft = zoneImportDraft(environment, header + row + "zone-import-south\t南区\t\t\t\n");

    mvc.perform(post("/api/servers/imports/preview").header("Authorization", bearer(login("ent-b")))
        .contentType(MediaType.APPLICATION_JSON).content(draft)).andExpect(status().isForbidden());
    mvc.perform(post("/api/servers/imports/preview").header("Authorization", token)
        .contentType(MediaType.APPLICATION_JSON).content(zoneImportDraft(environment, header + row + row)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(false))
        .andExpect(jsonPath("$.data.rows[1].line").value(3));
    var plan = previewZoneImport(token, draft);
    assertThat(plan.get("rows").get(0).get("capacity").asInt()).isEqualTo(500);
    assertThat(zones.findByTenantIdAndEnvironmentIdOrderBySortOrderAscIdAsc(tenantA, environment)).isEmpty();

    String confirm = zoneImportConfirmation(draft, plan);
    mvc.perform(post("/api/servers/imports").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
        .content(confirm.replace("zone-import-north", "zone-import-tampered"))).andExpect(status().isConflict());
    mvc.perform(post("/api/servers/imports").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
        .content(confirm)).andExpect(status().isOk()).andExpect(jsonPath("$.data.createdIds.length()").value(2));
    mvc.perform(post("/api/servers/imports").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
        .content(confirm)).andExpect(status().isConflict());
    var created = zones.findByTenantIdAndEnvironmentIdOrderBySortOrderAscIdAsc(tenantA, environment);
    assertThat(created).extracting(Zone::getName).containsExactly("zone-import-south", "zone-import-north");
    assertThat(created).allSatisfy(zone -> {
      assertThat(zone.getGameId()).isEqualTo(game);
      assertThat(zone.getStatus()).isEqualTo("OFFLINE");
      assertThat(zone.getObservedStatus()).isNull();
      assertThat(zone.getObservedOnlineCount()).isNull();
      assertThat(zone.getObservedLoginOpen()).isNull();
      assertThat(zone.getPrimaryApiBindingId()).isNull();
    });
  }

  @Test
  void zoneImportRollsBackPreviouslyCreatedRowsAndAuditsWhenDatabaseRejectsLaterRow() throws Exception {
    long game = gameForCapabilityTest("zone-import-rollback");
    long environment = environmentForCapabilityTest(game);
    Zone existing = new Zone();
    existing.setTenantId(tenantB);
    existing.setName("zone-import-private-collision");
    zones.saveAndFlush(existing);
    String token = bearer(login("ent-a"));
    String draft = zoneImportDraft(environment, "name\tregion\tcapacity\ttags\tsortOrder\n"
        + "zone-import-rolled-back\t北区\t10\t\t0\nzone-import-private-collision\t北区\t10\t\t1");
    var plan = previewZoneImport(token, draft);
    long auditCount = audits.count();
    mvc.perform(post("/api/servers/imports").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
        .content(zoneImportConfirmation(draft, plan))).andExpect(status().isConflict());
    assertThat(zones.findByTenantIdAndEnvironmentIdOrderBySortOrderAscIdAsc(tenantA, environment)).isEmpty();
    assertThat(audits.count()).isEqualTo(auditCount);
  }

  private String zoneImportDraft(long environmentId, String text) throws Exception {
    return json.writeValueAsString(Map.of("environmentId", environmentId, "text", text));
  }

  private JsonNode previewZoneImport(String token, String draft) throws Exception {
    var result = mvc.perform(post("/api/servers/imports/preview").header("Authorization", token)
        .contentType(MediaType.APPLICATION_JSON).content(draft)).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.valid").value(true)).andReturn();
    return json.readTree(result.getResponse().getContentAsString()).get("data");
  }

  private String zoneImportConfirmation(String draft, JsonNode plan) throws Exception {
    return json.writeValueAsString(Map.of("draft", json.readTree(draft), "stamp", plan.get("stamp").asText()));
  }

  private long gameForCapabilityTest(String key) {
    Game game = new Game();
    game.setTenantId(tenantA);
    game.setGameKey(key);
    game.setName(key);
    return games.save(game).getId();
  }

  private long environmentForCapabilityTest(long game) {
    GameEnvironment environment = new GameEnvironment();
    environment.setTenantId(tenantA);
    environment.setGameId(game);
    environment.setEnvironmentKey("dev");
    environment.setName("Dev");
    return environments.save(environment).getId();
  }

  private void seedQuotas(long tenant) {
    for (String key : List.of("members", "games", "environments", "plugins", "task_concurrency",
        "export_rows_per_day", "api_requests_per_minute", "storage_mb")) {
      TenantQuota quota = new TenantQuota();
      quota.setTenantId(tenant);
      quota.setQuotaKey(key);
      quota.setLimitValue(1000);
      quotas.save(quota);
    }
  }

  private void seedTenant(long tenant) {
    for (String key : List.of("members", "games", "environments", "plugins", "task_concurrency",
        "export_rows_per_day", "api_requests_per_minute", "storage_mb")) {
      TenantQuota existing = quotas.findByTenantIdAndQuotaKey(tenant, key).orElse(null);
      if (existing != null) continue;
      TenantQuota quota = new TenantQuota();
      quota.setTenantId(tenant);
      quota.setQuotaKey(key);
      quota.setLimitValue(1000);
      quotas.save(quota);
    }
  }

  private void seedFieldPolicies(long tenant) {
    FieldPolicy policy = new FieldPolicy();
    policy.setTenantId(tenant);
    policy.setResourceKind("players");
    policy.setFieldName("accountId");
    policy.setClassification(FieldPolicy.PII);
    policy.setMasked(true);
    policy.setMaskPattern("ACCOUNT");
    policy.setViewPermission("players:read");
    policy.setExportPermission("players:export");
    fieldPolicies.save(policy);
  }

  private void seedEntitlements(long tenant) {
    for (String feature : List.of("core.platform", "core.query", "core.operations", "core.exports")) {
      Entitlement entitlement = new Entitlement();
      entitlement.setTenantId(tenant);
      entitlement.setFeatureKey(feature);
      entitlement.setPlanKey("ENTERPRISE");
      entitlement.setEnabled(true);
      entitlements.save(entitlement);
    }
  }

  private void saveUser(String name, String role, long tenant) {
    User user = new User();
    user.setUsername(name);
    user.setTenantId(tenant);
    user.setPassword(encoder.encode("secret"));
    user.setRole(role);
    user.setEnabled(true);
    users.save(user);
  }

  private String login(String name) throws Exception {
    String out = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("username", name, "password", "secret"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(out).path("data").path("token").asText();
  }

  private String bearer(String token) {
    return "Bearer " + token;
  }

  // ---------------------------------------------------------------- 4.1 scope

  @Test
  void gameAndEnvironmentScopeIsResolvedAndQuotaEnforced() throws Exception {
    String token = login("ent-a");
    mvc.perform(post("/api/admin/platform/games").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("gameKey", "game.alpha", "name", "Alpha", "platforms", "PC,Mobile"))))
        .andExpect(status().isOk());
    long gameId = games.findByTenantIdAndGameKey(tenantA, "game.alpha").orElseThrow().getId();

    mvc.perform(post("/api/admin/platform/games/" + gameId + "/environments").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("environmentKey", "prod", "stage", "PROD", "name", "Alpha Prod"))))
        .andExpect(status().isOk());

    GameEnvironment environment = environments
        .findByTenantIdAndGameIdAndEnvironmentKey(tenantA, gameId, "prod").orElseThrow();
    assertThat(environment.getStage()).isEqualTo("PROD");

    // A cross-tenant environment reference must fail closed instead of silently widening scope.
    String otherToken = login("ent-b");
    mvc.perform(get("/api/admin/platform/environments/" + environment.getId()).header("Authorization", bearer(otherToken)))
        .andExpect(status().isBadRequest());

    // Header-driven scope resolves inside the verified tenant and rejects an unknown game.
    mvc.perform(get("/api/admin/platform/games").header("Authorization", bearer(token)).header("X-Game", "game.alpha"))
        .andExpect(status().isOk());
    mvc.perform(get("/api/admin/platform/games").header("Authorization", bearer(token)).header("X-Game", "game.missing"))
        .andExpect(status().isBadRequest());

    TenantQuota quota = quotas.findByTenantIdAndQuotaKey(tenantA, "games").orElseThrow();
    assertThat(quota.getUsedValue()).isEqualTo(1);
  }

  @Test
  void suspendedTenantRejectsRequestsAndReadOnlyTenantRejectsWrites() throws Exception {
    String token = login("ent-a");
    mvc.perform(post("/api/admin/platform/tenant/state").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"state\":\"READ_ONLY\",\"reason\":\"billing\"}"))
        .andExpect(status().isOk());
    mvc.perform(get("/api/admin/platform/games").header("Authorization", bearer(token))).andExpect(status().isOk());
    mvc.perform(post("/api/admin/platform/games").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"gameKey\":\"game.beta\",\"name\":\"Beta\"}"))
        .andExpect(status().isForbidden());

    mvc.perform(post("/api/admin/platform/tenant/state").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"state\":\"SUSPENDED\",\"reason\":\"abuse\"}"))
        .andExpect(status().isOk());
    mvc.perform(get("/api/admin/platform/games").header("Authorization", bearer(token))).andExpect(status().isForbidden());
  }

  // ------------------------------------------------------------- 4.2 metamodel

  @Test
  void resourcePublishValidatesReferencesAndSupportsRollbackAndDiff() throws Exception {
    String token = login("ent-a");
    String schema = "{\"type\":\"object\",\"properties\":{\"title\":{\"type\":\"string\",\"default\":\"untitled\"}},"
        + "\"required\":[\"title\"]}";
    String create = json.writeValueAsString(Map.of("resourceKey", "core.mail-template", "kind", "page",
        "scope", "TENANT", "schema", json.readTree(schema)));
    long id = json.readTree(mvc.perform(post("/api/resources").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(create)).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString()).path("data").path("id").asLong();

    mvc.perform(get("/api/resources/" + id + "/validate").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(true));
    mvc.perform(post("/api/resources/" + id + "/publish").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"changeNote\":\"first\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.data.versionNumber").value(1));
    assertThat(resources.findByTenantIdAndId(tenantA, id).orElseThrow().getStatus())
        .isEqualTo(ResourceDefinition.ACTIVE);

    mvc.perform(put("/api/resources/" + id).header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("schema", json.readTree(
            "{\"type\":\"object\",\"properties\":{\"title\":{\"type\":\"string\"},\"body\":{\"type\":\"string\"}}}")))))
        .andExpect(status().isOk());
    mvc.perform(get("/api/resources/" + id + "/diff").param("from", "1").param("to", "2")
        .header("Authorization", bearer(token))).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.changes").isNotEmpty());

    mvc.perform(post("/api/resources/" + id + "/rollback").param("version", "1")
        .header("Authorization", bearer(token))).andExpect(status().isOk());
    assertThat(resourceVersions.findByTenantIdAndResourceIdOrderByVersionNumberDesc(tenantA, id)).hasSize(3);

    // Namespacing is enforced so a plugin cannot shadow a core resource key.
    mvc.perform(post("/api/resources").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"resourceKey\":\"unscoped\",\"kind\":\"page\",\"schema\":{}}"))
        .andExpect(status().isBadRequest());

    // An invalid schema is rejected before it can be published.
    mvc.perform(post("/api/resources").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"resourceKey\":\"core.bad\",\"kind\":\"page\",\"schema\":{\"type\":123}}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void configPackageExportAndImportDryRunReportConflicts() throws Exception {
    String token = login("ent-a");
    mvc.perform(post("/api/resources").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"resourceKey\":\"core.players-page\",\"kind\":\"page\",\"schema\":{\"type\":\"object\"}}"))
        .andExpect(status().isOk());
    String exported = mvc.perform(get("/api/resources/packages/export").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.checksum").isNotEmpty())
        .andReturn().getResponse().getContentAsString();
    JsonNode manifest = json.readTree(exported).path("data");
    mvc.perform(post("/api/resources/packages/import").param("dryRun", "true").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(manifest.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.dryRun").value(true))
        .andExpect(jsonPath("$.data.plan[0].action").value("UPDATE"));
  }

  // ---------------------------------------------------------------- 4.3 query

  @Test
  void declarativeQueryRunsWithTenantIsolationPagingAndAggregation() throws Exception {
    String token = login("ent-a");
    savePlayer(tenantA, "alpha-1", 120L);
    savePlayer(tenantA, "alpha-2", 30L);
    savePlayer(tenantB, "beta-1", 999L);

    mvc.perform(post("/api/queries/definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("queryKey", "core.players-by-gold", "name", "Players by gold",
            "source", "players",
            "definition", Map.of("fields", List.of("id", "accountId", "status", "gold"),
                "filters", List.of(Map.of("field", "status", "operator", "EQ", "value", "ACTIVE")),
                "sort", "-gold",
                "aggregations", List.of(Map.of("function", "SUM", "field", "gold", "alias", "totalGold")))))))
        .andExpect(status().isOk());
    long id = queryDefinitions.findByTenantIdAndQueryKey(tenantA, "core.players-by-gold").orElseThrow().getId();
    mvc.perform(post("/api/queries/definitions/" + id + "/publish").header("Authorization", bearer(token)))
        .andExpect(status().isOk());

    mvc.perform(post("/api/queries/core.players-by-gold/run").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"page\":0,\"pageSize\":10}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value(2))
        // The tenant-B player is never visible, and the masked account id is returned masked.
        .andExpect(jsonPath("$.data.rows[0].gold").value(120))
        .andExpect(jsonPath("$.data.rows[0].accountId").value(org.hamcrest.Matchers.containsString("*")))
        .andExpect(jsonPath("$.data.aggregates[0].value").value(150));

    mvc.perform(post("/api/queries/core.players-by-gold/run").header("Authorization", bearer(login("ent-b")))
        .contentType(MediaType.APPLICATION_JSON).content("{\"page\":0,\"pageSize\":10}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));

    // Field allow-listing rejects predicates on undeclared fields.
    mvc.perform(post("/api/queries/core.players-by-gold/run").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"filters\":[{\"field\":\"password\",\"operator\":\"EQ\",\"value\":\"x\"}]}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void queryDefinitionCannotNameAnUnregisteredSource() throws Exception {
    String token = login("ent-a");
    mvc.perform(post("/api/queries/definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"queryKey\":\"core.raw\",\"name\":\"raw\",\"source\":\"users\",\"definition\":{\"fields\":[\"password\"]}}"))
        .andExpect(status().isOk());
    long id = queryDefinitions.findByTenantIdAndQueryKey(tenantA, "core.raw").orElseThrow().getId();
    mvc.perform(post("/api/queries/definitions/" + id + "/publish").header("Authorization", bearer(token)))
        .andExpect(status().isBadRequest());
  }

  // -------------------------------------------------------------- 4.4 command

  @Test
  void versionedCommandCannotExecuteAfterItsDefinitionChangesDuringApproval() throws Exception {
    String token = login("ent-a");
    commandConnection();
    Player player = savePlayer(tenantA, "versioned-target", 5L);
    String key = "page.versioned";
    String url = "/api/commands/" + key;
    Map<String, Object> definition = new HashMap<>(Map.of("commandKey", key, "name", "Versioned",
        "riskLevel", "HIGH", "executorKind", "REMOTE", "executorRef", "connection:mock#/grant",
        "targetSpec", Map.of("kind", "PLAYER"), "inputSchema", Map.of("type", "object", "required", List.of("accountId"))));
    String first = mvc.perform(post("/api/commands/definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(definition)))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    String version = json.readTree(first).path("data").path("version").asText();
    String body = json.writeValueAsString(Map.of("accountId", player.getAccountId()));
    mvc.perform(post(url + "/preview").param("version", version).header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.targetCount").value(1));
    String submitted = mvc.perform(post(url).param("version", version).param("confirm", "true")
        .header("Authorization", bearer(token)).header("Idempotency-Key", "page-command-versioned")
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isAccepted())
        .andExpect(jsonPath("$.data.status").value("PENDING_APPROVAL")).andReturn().getResponse().getContentAsString();
    long taskId = json.readTree(submitted).path("data").path("id").asLong();
    definition.put("executorRef", "connection:another#/grant");
    mvc.perform(post("/api/commands/definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(definition))).andExpect(status().isOk());
    mvc.perform(post(url + "/preview").param("version", version).header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isConflict());
    mvc.perform(post(url).param("version", version).header("Authorization", bearer(token))
        .header("Idempotency-Key", "page-command-versioned").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isAccepted()).andExpect(jsonPath("$.data.id").value(taskId));
    mvc.perform(post("/api/commands/" + taskId + "/approve").header("Authorization", bearer(saveApprover(tenantA))))
        .andExpect(status().isOk());
    commandWorker.processOnce();
    OperationTask task = tasks.findById(taskId).orElseThrow();
    assertThat(task.getStatus()).isEqualTo("FAILED");
    assertThat(task.getFailureClass()).isEqualTo("PERMANENT");
    assertThat(task.getResultMessage()).contains("命令定义版本已变更");
  }

  @Test
  void commandPreviewThenSubmitRunsThroughWorkerWithIdempotency() throws Exception {
    String token = login("ent-a");
    RemoteConnection connection = commandConnection();
    Player player = savePlayer(tenantA, "alpha-9", 5L);
    mvc.perform(post("/api/commands/definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("commandKey", "core.grant-item", "name", "Grant item", "category", "assets",
            "riskLevel", "HIGH", "executorKind", "REMOTE", "executorRef", "connection:mock#/grant",
            "targetSpec", Map.of("kind", "PLAYER"),
            "inputSchema", Map.of("type", "object", "required", List.of("targetPlayerIds"),
                "properties", Map.of("targetPlayerIds", Map.of("type", "array"),
                    "itemId", Map.of("type", "string", "default", "sword")))))))
        .andExpect(status().isOk());

    mvc.perform(post("/api/commands/core.grant-item/preview").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("targetPlayerIds", List.of(String.valueOf(player.getId()))))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.dryRun").value(true))
        .andExpect(jsonPath("$.data.targetCount").value(1))
        .andExpect(jsonPath("$.data.approvalRequired").value(true));

    String body = json.writeValueAsString(Map.of("targetPlayerIds", List.of(String.valueOf(player.getId())),
        "itemId", "sword"));
    String accepted = mvc.perform(post("/api/commands/core.grant-item").header("Authorization", bearer(token))
        .header("Idempotency-Key", "grant-1").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    long taskId = json.readTree(accepted).path("data").path("id").asLong();
    assertThat(tasks.findById(taskId).orElseThrow().getStatus()).isEqualTo(OperationTask.PENDING_APPROVAL);

    // High-risk commands cannot be executed by their own submitter.
    mvc.perform(post("/api/commands/" + taskId + "/approve").header("Authorization", bearer(token)))
        .andExpect(status().isBadRequest());

    String approver = saveApprover(tenantA);
    mvc.perform(post("/api/commands/" + taskId + "/approve").header("Authorization", bearer(approver)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("QUEUED"));

    // A connection edited after approval must never receive the request under the old approval.
    connection.setBaseUrl("http://127.0.0.1:2");
    remoteConnections.saveAndFlush(connection);
    commandWorker.processOnce();
    OperationTask task = tasks.findById(taskId).orElseThrow();
    assertThat(task.getStatus()).isEqualTo("FAILED");
    assertThat(task.getFailureClass()).isEqualTo("PERMANENT");
    assertThat(task.getResultMessage()).contains("远端连接配置已变更");

    // Replaying the same idempotency key must not create a second task.
    long before = tasks.count();
    mvc.perform(post("/api/commands/core.grant-item").header("Authorization", bearer(token))
        .header("Idempotency-Key", "grant-1").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isAccepted());
    assertThat(tasks.count()).isEqualTo(before);
  }

  @Test
  void aliasesForTheSamePlayerCannotCreateAnApprovableBatch() throws Exception {
    String token = login("ent-a");
    RemoteConnection connection = commandConnection();
    Player player = savePlayer(tenantA, "same-destination", 5L);
    Player different = savePlayer(tenantA, "different-destination", 5L);
    String command = "/api/commands/core.target-batch";
    mvc.perform(post("/api/commands/definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
            "commandKey", "core.target-batch", "name", "Batch command", "executorKind", "REMOTE",
            "executorRef", "connection:" + connection.getName() + "#/grant", "riskLevel", "HIGH", "targetSpec", Map.of("kind", "PLAYER"),
            "inputSchema", Map.of("type", "object")))))
        .andExpect(status().isOk());
    String duplicate = json.writeValueAsString(Map.of("targetPlayerIds", List.of(player.getId().toString(),
        player.getAccountId(), different.getAccountId())));
    mvc.perform(post(command + "/preview").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(duplicate))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(false))
        .andExpect(jsonPath("$.data.targetCount").value(2)).andExpect(jsonPath("$.data.errors[0]").value("请移除重复选择的玩家"));
    mvc.perform(post(command).param("confirm", "true").header("Authorization", bearer(token))
        .header("Idempotency-Key", "duplicate-target-alias").contentType(MediaType.APPLICATION_JSON).content(duplicate))
        .andExpect(status().isBadRequest());
    assertThat(tasks.count()).isZero();
    assertThat(idempotency.count()).isZero();
  }

  private RemoteConnection commandConnection() {
    RemoteConnection connection = new RemoteConnection();
    connection.setTenantId(tenantA);
    connection.setName("mock");
    connection.setBaseUrl("http://127.0.0.1:1");
    return remoteConnections.saveAndFlush(connection);
  }

  @Test
  void operationCommandExecutorBridgesExistingOperations() throws Exception {
    String token = login("ent-a");
    mvc.perform(post("/api/commands/definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("commandKey", "core.send-mail", "name", "Send mail", "category", "mail",
            "riskLevel", "LOW", "executorKind", "OPERATION", "executorRef", "mails",
            "targetSpec", Map.of("kind", "ALL"),
            "inputSchema", Map.of("type", "object", "required", List.of("title"),
                "properties", Map.of("title", Map.of("type", "string"), "content", Map.of("type", "string")))))))
        .andExpect(status().isOk());
    String accepted = mvc.perform(post("/api/commands/core.send-mail").header("Authorization", bearer(token))
        .header("Idempotency-Key", "mail-1").contentType(MediaType.APPLICATION_JSON)
        .content("{\"title\":\"maintenance\",\"content\":\"22:00\"}"))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    long taskId = json.readTree(accepted).path("data").path("id").asLong();
    assertThat(tasks.findById(taskId).orElseThrow().getStatus()).isEqualTo(OperationTask.QUEUED);

    commandWorker.processOnce();
    OperationTask task = tasks.findById(taskId).orElseThrow();
    assertThat(task.getStatus()).isIn("SUCCEEDED", "PARTIAL_FAILED");
    assertThat(task.getSucceededItems()).isGreaterThan(0);
  }

  // ------------------------------------------------- 4.8 governance and MFA

  @Test
  void fieldMaskingApprovalAndAnomalyDetectionAreTenantScoped() throws Exception {
    String token = login("ent-a");
    mvc.perform(get("/api/security/fields").param("resourceKind", "players").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].fieldName").value("accountId"));

    long policyId = fieldPolicies.findByTenantIdAndResourceKindAndFieldName(tenantA, "players", "accountId")
        .orElseThrow().getId();
    String granted = mvc.perform(post("/api/security/decryption-grants").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("resourceKind", "players", "fieldName", "accountId",
            "reason", "support case #123"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    long grantId = json.readTree(granted).path("data").path("id").asLong();
    // Self-approval is rejected so unmasking always involves a second principal.
    mvc.perform(post("/api/security/decryption-grants/" + grantId + "/approve").header("Authorization", bearer(token)))
        .andExpect(status().isBadRequest());
    assertThat(policyId).isPositive();

    mvc.perform(get("/api/security/anomalies").header("Authorization", bearer(token)))
        .andExpect(status().isOk());

    // Field policy management is admin-only.
    mvc.perform(get("/api/security/fields").header("Authorization", bearer(login("ent-b"))))
        .andExpect(status().isOk());
  }

  @Test
  void defaultLegacyExportRequiresApprovalAndRecordsUsage() throws Exception {
    String token = login("ent-a");
    jdbc.update("""
        INSERT INTO tenant_members(tenant_id,user_id,role,enabled)
        SELECT tenant_id,id,role,TRUE FROM users WHERE tenant_id=? AND username='ent-a'
        """, tenantA);
    assertThat(jdbc.update("""
        INSERT INTO member_role_assignments(tenant_member_id,role_id,scope_id)
        SELECT m.id,r.id,s.id FROM tenant_members m JOIN users u ON u.id=m.user_id
        JOIN roles r ON r.identity_key='SYSTEM_ADMIN'
        JOIN resource_scopes s ON s.tenant_id=m.tenant_id AND s.scope_type='TENANT' AND s.scope_key='*'
        WHERE m.tenant_id=? AND u.username='ent-a'
        """, tenantA)).isEqualTo(1);
    savePlayer(tenantA, "alpha-export", 10L);
    mvc.perform(post("/api/queries/definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("queryKey", "core.export-players", "name", "Export players",
            "source", "players",
            "definition", Map.of("fields", List.of("id", "accountId", "status", "gold"))))))
        .andExpect(status().isOk());
    long queryId = queryDefinitions.findByTenantIdAndQueryKey(tenantA, "core.export-players").orElseThrow().getId();
    mvc.perform(post("/api/queries/definitions/" + queryId + "/publish").header("Authorization", bearer(token)))
        .andExpect(status().isOk());

    String requested = mvc.perform(post("/api/exports").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"queryKey\":\"core.export-players\",\"query\":{\"page\":0,\"pageSize\":100},\"format\":\"CSV\"}"))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    long exportId = json.readTree(requested).path("data").path("id").asLong();
    ExportJob pending = exportJobs.findById(exportId).orElseThrow();
    assertThat(pending.getStatus()).isEqualTo(ExportJob.PENDING_APPROVAL);
    assertThat(pending.getApprovalState()).isEqualTo("PENDING");

    mvc.perform(post("/api/self-service/queries/core.export-players/export")
        .header("Authorization", bearer(token)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value(ExportJob.PENDING_APPROVAL))
        .andExpect(jsonPath("$.data.approvalState").value("PENDING"));

    String approver = saveApprover(tenantA);
    mvc.perform(post("/api/exports/" + exportId + "/approve").header("Authorization", bearer(approver)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PENDING"));

    commandWorker.processOnce();
    ExportJob completed = exportJobs.findById(exportId).orElseThrow();
    assertThat(completed.getStatus()).as("failure reason: %s", completed.getFailureReason())
        .isEqualTo(ExportJob.SUCCEEDED);
    assertThat(completed.getRowCount()).isEqualTo(1);
    assertThat(completed.getWatermark()).contains("export");
    // The masked field must not appear in cleartext in the exported artifact.
    byte[] content = exportContent(exportId, token);
    assertThat(new String(content)).doesNotContain("alpha-export");
    assertThat(new String(content)).contains("***");
  }

  private byte[] exportContent(long id, String token) throws Exception {
    return mvc.perform(get("/api/exports/" + id + "/content").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
  }

  // ------------------------------------------------------------ 4.10 billing

  @Test
  void plansEntitlementsLicensingAndUsageAreEnforced() throws Exception {
    String token = login("ent-a");
    mvc.perform(get("/api/admin/licensing/entitlements").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data").isNotEmpty());
    mvc.perform(get("/api/admin/licensing/usage").header("Authorization", bearer(token)))
        .andExpect(status().isOk());
    mvc.perform(post("/api/admin/licensing/usage").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"usageKey\":\"api.calls\",\"quantity\":25,\"reference\":\"smoke\"}"))
        .andExpect(status().isOk());
    assertThat(usageEvents.summarizeSince(tenantA, java.time.Instant.now().minusSeconds(3600))).isNotEmpty();

    String issued = mvc.perform(post("/api/admin/licensing/licenses").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"planKey\":\"ENTERPRISE\",\"edition\":\"enterprise\",\"seats\":25,\"validDays\":365}"))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    String licenseKey = json.readTree(issued).path("data").path("licenseKey").asText();
    mvc.perform(post("/api/admin/licensing/licenses/verify").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("licenseKey", licenseKey))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.signatureValid").value(true))
        .andExpect(jsonPath("$.data.usable").value(true));

    // A tampered license must fail signature verification.
    LicenseKey stored = licenses.findByLicenseKey(licenseKey).orElseThrow();
    stored.setLicenseJson(stored.getLicenseJson().replace("25", "999"));
    licenses.save(stored);
    mvc.perform(post("/api/admin/licensing/licenses/verify").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("licenseKey", licenseKey))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.signatureValid").value(false))
        .andExpect(jsonPath("$.data.usable").value(false));

    // Entitlement gating is enforced at the service boundary.
    mvc.perform(post("/api/admin/licensing/plans").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"planKey\":\"NOT_A_PLAN\"}"))
        .andExpect(status().isBadRequest());
  }

  // ------------------------------------------------------------- 4.6/4.7 flow

  @Test
  void connectorBindingHealthAndWorkflowCountersignAreAuditable() throws Exception {
    String token = login("ent-a");
    mvc.perform(post("/api/connectors").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"bindingKey\":\"core.players-edge\",\"connectorKey\":\"players-edge\",\"protocol\":\"HTTP\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.bindingKey").value("core.players-edge"));
    mvc.perform(get("/api/connectors").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].connectorKey").value("players-edge"));

    // A connector binding without an endpoint reports UNCONFIGURED instead of throwing.
    long bindingId = connectorBindings.findByTenantIdAndBindingKey(tenantA, "core.players-edge").orElseThrow().getId();
    mvc.perform(post("/api/connectors/" + bindingId + "/health").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("UNCONFIGURED"));

    mvc.perform(post("/api/workflows/definitions").param("key", "release-approval")
        .header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON)
        .content("{\"nodes\":[{\"key\":\"approval\",\"type\":\"APPROVAL\",\"approvalsRequired\":2,"
            + "\"escalateAfterSeconds\":3600,\"escalateToRole\":\"ADMIN\"}]}"))
        .andExpect(status().isOk());
    String started = mvc.perform(post("/api/workflows/instances").param("key", "release-approval")
        .param("businessType", "config-release").header("Idempotency-Key", "wf-countersign")
        .header("Authorization", bearer(token))).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    long instanceId = json.readTree(started).path("data").path("id").asLong();

    String approver = saveApprover(tenantA);
    // The first approval is recorded but the instance stays PENDING until the countersign arrives.
    mvc.perform(post("/api/workflows/" + instanceId + "/approve").header("Authorization", bearer(approver)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PENDING"));
    WorkflowTask task = workflowTasks.findByTenantIdAndInstanceIdOrderByIdAsc(tenantA, instanceId).get(0);
    assertThat(task.getApprovalsRequired()).isEqualTo(2);
    assertThat(task.getApprovalsReceived()).isEqualTo(1);
    assertThat(task.getEscalateToRole()).isEqualTo("ADMIN");

    saveUser("ent-a2", "APPROVER", tenantA);
    String second = login("ent-a2");
    mvc.perform(post("/api/workflows/" + instanceId + "/approve").header("Authorization", bearer(second)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("APPROVED"));

    mvc.perform(get("/api/workflows/" + instanceId + "/timeline").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.events[0].decisions").isNotEmpty());
    assertThat(outbox.findByTenantIdAndIdempotencyKey(tenantA, "workflow:execute:" + instanceId)).isPresent();
  }

  @Test
  void metricsExposeQueryAndCommandCountersWithSloBudgets() throws Exception {
    String token = login("ent-a");
    savePlayer(tenantA, "alpha-metric", 1L);
    mvc.perform(post("/api/queries/definitions").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("queryKey", "core.metrics", "name", "metrics", "source", "players",
            "definition", Map.of("fields", List.of("id", "status"))))))
        .andExpect(status().isOk());
    mvc.perform(post("/api/queries/core.metrics/run").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isOk());
    Map<String, Object> snapshot = metrics.snapshot(tenantA);
    assertThat(snapshot).containsKeys("counters", "timings");
    @SuppressWarnings("unchecked")
    Map<String, Object> timings = (Map<String, Object>) snapshot.get("timings");
    assertThat(timings).containsKey("query.list");
    mvc.perform(get("/api/admin/observability/slo").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.timings").exists());
  }

  @Test
  void observabilityOnlyShowsCurrentTenantsCountersAndTimings() throws Exception {
    recordMetrics(tenantA, 2, 15);
    recordMetrics(tenantB, 7, 75);
    assertThat(TenantContext.get()).isNull();
    var globalOnly = meters.counter("gmweb_platform_fixture");
    double previous = globalOnly.count();
    metrics.increment("platform.fixture");
    assertThat(globalOnly.count()).isEqualTo(previous + 1);

    mvc.perform(get("/api/admin/observability/slo").header("Authorization", bearer(login("ent-a"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.counters['command.succeeded']").value(2))
        .andExpect(jsonPath("$.data.timings['query.list'].averageMs").value(15))
        .andExpect(jsonPath("$.data.counters['platform.fixture']").doesNotExist());
    mvc.perform(get("/api/admin/observability/slo").header("Authorization", bearer(login("ent-b"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.counters['command.succeeded']").value(7))
        .andExpect(jsonPath("$.data.timings['query.list'].averageMs").value(75));
  }

  @Test
  void observabilityResetLeavesTheOtherTenantsSamplesIntact() throws Exception {
    String tenantAAuth = bearer(login("ent-a"));
    String tenantBAuth = bearer(login("ent-b"));
    recordMetrics(tenantA, 3, 16);
    recordMetrics(tenantB, 8, 75);
    var processSeries = meters.counter("gmweb_command_succeeded");
    double beforeReset = processSeries.count();

    mvc.perform(post("/api/admin/observability/reset").header("Authorization", tenantAAuth))
        .andExpect(status().isOk());
    mvc.perform(get("/api/admin/observability/slo").header("Authorization", tenantAAuth))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.counters['command.succeeded']").doesNotExist())
        .andExpect(jsonPath("$.data.timings['query.list']").doesNotExist());
    mvc.perform(get("/api/admin/observability/slo").header("Authorization", tenantBAuth))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.counters['command.succeeded']").value(8))
        .andExpect(jsonPath("$.data.timings['query.list'].averageMs").value(75));
    assertThat(processSeries.count()).isEqualTo(beforeReset);
  }

  private void recordMetrics(long tenantId, long count, long millis) {
    try (var context = new BackgroundExecutionContext(tenantId, null, null, "metrics-fixture")) {
      metrics.increment("command.succeeded", count);
      metrics.recordDuration("query.list", Duration.ofMillis(millis));
    }
  }

  @Test
  void auditSearchIsTenantScopedAndTraceable() throws Exception {
    String token = login("ent-a");
    mvc.perform(get("/api/audit-logs").param("action", "TENANT_STATE_CHANGED").header("Authorization", bearer(token)))
        .andExpect(status().isOk());
    mvc.perform(post("/api/admin/platform/tenant/state").header("Authorization", bearer(token))
        .contentType(MediaType.APPLICATION_JSON).content("{\"state\":\"READ_ONLY\",\"reason\":\"audit\"}"))
        .andExpect(status().isOk());
    mvc.perform(get("/api/audit-logs").param("action", "TENANT_STATE_CHANGED").header("Authorization", bearer(token)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data").isNotEmpty());
    mvc.perform(get("/api/audit-logs").param("action", "TENANT_STATE_CHANGED")
        .header("Authorization", bearer(login("ent-b"))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
    // A supplied trace id is echoed so browser and server logs correlate.
    mvc.perform(get("/api/admin/platform/games").header("Authorization", bearer(token))
        .header("X-Trace-Id", "trace-smoke-1"))
        .andExpect(status().isOk()).andExpect(header().string("X-Trace-Id", "trace-smoke-1"));
  }

  private Player savePlayer(long tenant, String accountId, long gold) {
    Player player = new Player();
    player.setTenantId(tenant);
    player.setAccountId(accountId);
    player.setNickname(accountId);
    player.setGold(gold);
    return players.save(player);
  }

  @Autowired PlayerRepository players;


  private String saveApprover(long tenant) throws Exception {
    String name = "ent-approver-" + UUID.randomUUID().toString().substring(0, 8);
    saveUser(name, "APPROVER", tenant);
    return login(name);
  }
}
