package com.gmweb.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Game;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.OperationTask;
import com.gmweb.model.Tenant;
import com.gmweb.model.User;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.UserRepository;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:gm-player-operations;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.worker.scheduling.enabled=false", "app.scheduler.enabled=false"})
@AutoConfigureMockMvc
class GamePlayerOperationHistoryHttpTest {
  private static final String HISTORY = "/api/game-players/operations";
  private static final String RECEIPT = "/api/game-players/item-grant-batches/receipt";
  private static final String COMMAND_RECEIPT = "/api/game-players/command-receipt";
  private static final String CHARACTER = "RoleA-中";
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users;
  @Autowired PasswordEncoder encoder;
  @Autowired GameRepository games;
  @Autowired GameEnvironmentRepository environments;
  @Autowired OperationTaskRepository tasks;
  @Autowired TenantRepository tenants;
  private GameEnvironment environment;
  private String admin;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    String path = System.getenv("GM_PLATFORM_MYSQL");
    if (path == null || path.isBlank()) return;
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(path)));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    properties.add("spring.datasource.url", () -> descriptor.path("url").asText());
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @BeforeEach void setUp() throws Exception {
    admin = login(user("ADMIN"));
    environment = environment(game());
  }

  @Test void exactTargetHistoryUsesStablePagesAndProjectsOnlySafeFacts() throws Exception {
    var accepted = new ArrayList<String>();
    for (int i = 0; i < 22; i++)
      accepted.add(0, task(1, environment, i % 2 == 0 ? "PLAYER_STATUS" : "PLAYER_ITEM_GRANT",
          payload(CHARACTER)).getId().toString());
    task(1, environment, "PLAYER_CHAT", payload("rolea-中"));
    task(1, environment, "PLAYER_KICK", payload(CHARACTER + " "));
    task(1, environment, "PLAYER_STATUS", "{\"characterId\":42}");
    task(1, environment, "PLAYER_STATUS", payload(CHARACTER) + " broken");
    task(1, environment, "REMOTE", payload(CHARACTER));
    var otherTenant = new Tenant();
    otherTenant.setTenantKey("history-" + UUID.randomUUID());
    otherTenant.setName("Other tenant fixture");
    task(tenants.saveAndFlush(otherTenant).getId(), environment, "PLAYER_CHAT", payload(CHARACTER));
    task(1, environment(game()), "PLAYER_CHAT", payload(CHARACTER));
    task(1, environment(games.findById(environment.getGameId()).orElseThrow()), "PLAYER_CHAT", payload(CHARACTER));
    var zoneTask = task(1, environment, "PLAYER_CHAT", payload(CHARACTER));
    zoneTask.setZoneId(55L);
    tasks.saveAndFlush(zoneTask);

    JsonNode first = page(admin, environment, CHARACTER, null);
    assertThat(ids(first)).containsExactlyElementsOf(accepted.subList(0, 20));
    assertThat(first.path("nextBeforeId").asText()).isEqualTo(accepted.get(19));
    assertThat(first.path("items").get(0).path("failureClass").asText()).isEqualTo("UNKNOWN");
    assertThat(first.toString()).doesNotContain("fixture-private-reason", "requestPayload", "playerTargetDigest");
    task(1, environment, "PLAYER_KICK", payload(CHARACTER));
    JsonNode second = page(admin, environment, CHARACTER, first.path("nextBeforeId").asText());
    assertThat(ids(second)).containsExactlyElementsOf(accepted.subList(20, 22));
    assertThat(second.path("nextBeforeId").isNull()).isTrue();
    assertThat(ids(page(admin, environment, "rolea-中", null))).hasSize(1);
  }

  @Test void scopedReadAndRevocationApplyToHistoryAndTheExistingCommandLink() throws Exception {
    User viewer = user("VIEWER");
    String token = login(viewer);
    String id = task(1, environment, "PLAYER_STATUS", payload(CHARACTER)).getId().toString();
    long scope = grantEnvironmentRead(viewer, environment);
    mvc.perform(get("/api/game-players/capabilities").headers(headers(token, environment)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.lookup").value(false))
        .andExpect(jsonPath("$.data.history").value(true));
    assertThat(ids(page(token, environment, CHARACTER, null))).containsExactly(id);
    mvc.perform(get("/api/commands/{id}", id).headers(headers(token, environment))).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.idText").value(id));
    var other = environment(games.findById(environment.getGameId()).orElseThrow());
    mvc.perform(get(HISTORY).headers(headers(token, other)).param("characterId", CHARACTER))
        .andExpect(status().isForbidden());
    jdbc.update("UPDATE resource_scopes SET enabled=false WHERE id=?", scope);
    mvc.perform(get(HISTORY).headers(headers(token, environment)).param("characterId", CHARACTER)
        .param("kind", "PLAYER_STATUS").param("status", OperationTask.MANUAL_REVIEW))
        .andExpect(status().isForbidden());
  }

  @Test void filtersByKindAndStatusBeforeChoosingTheExactCursor() throws Exception {
    var matching = new ArrayList<String>();
    for (int i = 0; i < 22; i++) {
      matching.add(0, task(1, environment, "PLAYER_STATUS", payload(CHARACTER)).getId().toString());
      task(1, environment, "PLAYER_CHAT", payload(CHARACTER));
      var pending = task(1, environment, "PLAYER_STATUS", payload(CHARACTER));
      pending.setStatus(OperationTask.PENDING_APPROVAL);
      tasks.saveAndFlush(pending);
    }
    task(1, environment(games.findById(environment.getGameId()).orElseThrow()), "PLAYER_STATUS", payload(CHARACTER));

    JsonNode first = page(admin, environment, CHARACTER, null, "PLAYER_STATUS", OperationTask.MANUAL_REVIEW);
    assertThat(ids(first)).containsExactlyElementsOf(matching.subList(0, 20));
    assertThat(first.path("nextBeforeId").asText()).isEqualTo(matching.get(19));
    assertThat((Iterable<JsonNode>) first.path("items")).allSatisfy(entry -> {
      assertThat(entry.path("kind").asText()).isEqualTo("PLAYER_STATUS");
      assertThat(entry.path("status").asText()).isEqualTo(OperationTask.MANUAL_REVIEW);
    });
    JsonNode second = page(admin, environment, CHARACTER, first.path("nextBeforeId").asText(),
        "PLAYER_STATUS", OperationTask.MANUAL_REVIEW);
    assertThat(ids(second)).containsExactlyElementsOf(matching.subList(20, 22));
    assertThat(second.path("nextBeforeId").isNull()).isTrue();
    assertThat(ids(page(admin, environment, CHARACTER, null, "PLAYER_KICK", null))).isEmpty();
    assertThat(ids(page(admin, environment, CHARACTER, null, null, OperationTask.PENDING_APPROVAL))).hasSize(20);
  }

  @Test void balancePreviewRequiresAStringAmountAtTheHttpBoundary() throws Exception {
    mvc.perform(post("/api/game-players/assets/balance-preview").headers(headers(admin, environment))
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(Map.of("characterId", CHARACTER, "currency", "GOLD", "direction", "ADD",
            "amount", 9_007_199_254_740_993L))))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        .andExpect(jsonPath("$.message").value("请输入有效的十进制金额"));
  }

  @Test void commandLookupUsesTheOriginalOperationIdAndCurrentReadScope() throws Exception {
    var viewer = user("VIEWER");
    String token = login(viewer);
    long scope = grantEnvironmentRead(viewer, environment);
    var other = environment(games.findById(environment.getGameId()).orElseThrow());
    var tenant = new Tenant();
    tenant.setTenantKey("lookup-" + UUID.randomUUID());
    tenant.setName("Lookup isolation fixture");
    long otherTenant = tenants.saveAndFlush(tenant).getId();
    String operationId = "cmd-fixture-A1";
    var matching = task(1, environment, "PLAYER_STATUS", payload(CHARACTER));
    matching.setOperationId(operationId);
    var caseVariant = task(1, environment, "PLAYER_CHAT", payload(CHARACTER));
    caseVariant.setOperationId("cmd-fixture-a1");
    var crossEnvironment = task(1, other, "PLAYER_STATUS", payload(CHARACTER));
    crossEnvironment.setOperationId(operationId);
    var crossTenant = task(otherTenant, environment, "PLAYER_STATUS", payload(CHARACTER));
    crossTenant.setOperationId(operationId);
    var nonCommand = task(1, environment, "PLAYER_STATUS", payload(CHARACTER));
    nonCommand.setOperationId(operationId);
    nonCommand.setCommandKey(null);
    tasks.saveAllAndFlush(java.util.List.of(matching, caseVariant, crossEnvironment, crossTenant, nonCommand));

    mvc.perform(get("/api/commands").headers(headers(token, environment)).param("operationId", operationId)
        .param("status", OperationTask.MANUAL_REVIEW)).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].operationId").value(operationId))
        .andExpect(jsonPath("$.data[0].idText").value(matching.getId().toString()));
    mvc.perform(get("/api/commands").headers(headers(token, environment)).param("operationId", operationId)
        .param("status", OperationTask.FAILED)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    mvc.perform(get("/api/commands").headers(headers(token, other)).param("operationId", operationId))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    mvc.perform(get("/api/commands").headers(headers(admin, environment)).param("operationId", "cmd-fixture"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    mvc.perform(get("/api/commands").headers(headers(admin, environment)).param("operationId", " "))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/commands").headers(headers(admin, environment)).param("operationId", "a".repeat(201)))
        .andExpect(status().isBadRequest());
    jdbc.update("UPDATE resource_scopes SET enabled=false WHERE id=?", scope);
    mvc.perform(get("/api/commands").headers(headers(token, environment)).param("operationId", operationId))
        .andExpect(status().isForbidden());
  }

  @Test void successfulHistoricalRetryShowsNoCurrentFailureWithoutRewritingTheStoredRecord() throws Exception {
    long id = task(1, environment, "PLAYER_STATUS", payload(CHARACTER)).getId();
    jdbc.update("UPDATE operation_tasks SET status='SUCCEEDED', failure_class='RETRYABLE', failed_items=0 WHERE id=?", id);
    var entry = page(admin, environment, CHARACTER, null).path("items").get(0);
    assertThat(entry.path("taskId").asText()).isEqualTo(Long.toString(id));
    assertThat(entry.path("status").asText()).isEqualTo(OperationTask.SUCCEEDED);
    assertThat(entry.path("failureClass").isNull()).isTrue();
    mvc.perform(get("/api/commands/{id}", id).headers(headers(admin, environment)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value(OperationTask.SUCCEEDED))
        .andExpect(jsonPath("$.data.failureClass").doesNotExist());
    assertThat(jdbc.queryForObject("SELECT failure_class FROM operation_tasks WHERE id=?", String.class, id))
        .isEqualTo("RETRYABLE");
  }

  @Test void historyRequiresAnExplicitValidGameEnvironmentAndCursor() throws Exception {
    mvc.perform(get(HISTORY).header("Authorization", "Bearer " + admin).param("characterId", CHARACTER))
        .andExpect(status().isBadRequest());
    mvc.perform(get(HISTORY).headers(headers(admin, environment)).param("characterId", CHARACTER)
        .param("beforeId", "0")).andExpect(status().isBadRequest());
    mvc.perform(get(HISTORY).headers(headers(admin, environment)).param("characterId", " "))
        .andExpect(status().isBadRequest());
    mvc.perform(get(HISTORY).headers(headers(admin, environment)).param("characterId", CHARACTER).param("kind", "REMOTE"))
        .andExpect(status().isBadRequest());
    mvc.perform(get(HISTORY).headers(headers(admin, environment)).param("characterId", CHARACTER).param("status", ""))
        .andExpect(status().isBadRequest());
  }

  @Test void batchAndCommandDetailsPreserveExactIdentifiersAlongsideNumericFields() throws Exception {
    long batchId = 9007199254740997L;
    long originalId = 9007199254740992L;
    long retryId = 9007199254740993L;
    String generated = acceptedBatch(1L, environment, "fixture", UUID.randomUUID().toString());
    jdbc.update("UPDATE player_item_grant_batches SET id=? WHERE id=?", batchId, Long.parseLong(generated));
    String request = json.writeValueAsString(Map.of("characterId", CHARACTER, "characterRevision", "role-1",
        "environmentVersion", 0, "lookupStamp", "a".repeat(64), "itemId", "00009", "itemRevision", "item-1",
        "catalogueStamp", "a".repeat(64), "quantity", 3, "reason", "fixture"));
    var original = task(1, environment, "PLAYER_ITEM_GRANT", request);
    var retry = task(1, environment, "PLAYER_ITEM_GRANT", request);
    jdbc.update("UPDATE operation_tasks SET id=?, item_grant_batch_id=? WHERE id=?", originalId, batchId, original.getId());
    jdbc.update("UPDATE operation_tasks SET id=?, item_grant_batch_id=?, item_grant_previous_task_id=? WHERE id=?",
        retryId, batchId, originalId, retry.getId());

    var result = mvc.perform(get("/api/game-players/item-grant-batches/{id}", batchId).headers(headers(admin, environment)))
        .andExpect(status().isOk()).andReturn();
    var data = json.readTree(result.getResponse().getContentAsString()).path("data");
    assertThat(data.path("id").longValue()).isEqualTo(batchId);
    assertThat(data.path("idText").textValue()).isEqualTo(Long.toString(batchId));
    assertThat(data.path("targets").get(0).path("taskIdText").textValue()).isEqualTo(Long.toString(originalId));
    var retried = data.path("targets").get(1);
    assertThat(retried.path("taskId").longValue()).isEqualTo(retryId);
    assertThat(retried.path("taskIdText").textValue()).isEqualTo(Long.toString(retryId));
    assertThat(retried.path("previousTaskId").longValue()).isEqualTo(originalId);
    assertThat(retried.path("previousTaskIdText").textValue()).isEqualTo(Long.toString(originalId));
    mvc.perform(get("/api/commands/{id}", retryId).headers(headers(admin, environment)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.idText").value(Long.toString(retryId)))
        .andExpect(jsonPath("$.data.itemGrantBatchIdText").value(Long.toString(batchId)));
  }

  @Test void lostBatchReceiptIsReadOnlyAndLimitedToItsExactOwnerTenantAndEnvironment() throws Exception {
    User owner = user("VIEWER");
    String token = login(owner);
    long scope = grantEnvironmentRead(owner, environment);
    var otherEnvironment = environment(games.findById(environment.getGameId()).orElseThrow());
    var otherTenant = new Tenant();
    otherTenant.setTenantKey("receipt-" + UUID.randomUUID());
    otherTenant.setName("Receipt isolation fixture");
    long foreignTenant = tenants.saveAndFlush(otherTenant).getId();
    String key = "receipt-" + UUID.randomUUID();
    String foreignKey = UUID.randomUUID().toString();
    String anotherEnvironmentKey = UUID.randomUUID().toString();
    String id = acceptedBatch(1L, environment, owner.getUsername(), key);
    acceptedBatch(foreignTenant, environment, owner.getUsername(), foreignKey);
    acceptedBatch(1L, otherEnvironment, owner.getUsername(), anotherEnvironmentKey);
    var actionCount = jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action='ITEM_GRANT_BATCH_SUBMITTED'", Long.class);
    var rowCount = jdbc.queryForObject("SELECT count(*) FROM player_item_grant_batches", Long.class);

    mvc.perform(get(RECEIPT).headers(headers(token, environment)).header("Idempotency-Key", key))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.batchId").value(id))
        .andExpect(jsonPath("$.data.idempotencyKey").doesNotExist())
        .andExpect(jsonPath("$.data.targets").doesNotExist())
        .andExpect(result -> assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store"));
    for (String missing : java.util.List.of(foreignKey, anotherEnvironmentKey, key.toUpperCase(java.util.Locale.ROOT), UUID.randomUUID().toString()))
      mvc.perform(get(RECEIPT).headers(headers(token, environment)).header("Idempotency-Key", missing))
          .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
    mvc.perform(get(RECEIPT).headers(headers(admin, environment)).header("Idempotency-Key", key))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
    mvc.perform(get(RECEIPT).header("Authorization", "Bearer " + token).header("Idempotency-Key", key))
        .andExpect(status().isBadRequest());
    jdbc.update("UPDATE resource_scopes SET enabled=false WHERE id=?", scope);
    mvc.perform(get(RECEIPT).headers(headers(token, environment)).header("Idempotency-Key", key))
        .andExpect(status().isForbidden());
    assertThat(jdbc.queryForObject("SELECT count(*) FROM player_item_grant_batches", Long.class)).isEqualTo(rowCount);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action='ITEM_GRANT_BATCH_SUBMITTED'", Long.class))
        .isEqualTo(actionCount);
  }

  @Test void commandReceiptResolvesOnlyExistingSingleRoleCommandsInTheExactCurrentScope() throws Exception {
    User owner = user("VIEWER");
    String token = login(owner);
    long scope = grantEnvironmentRead(owner, environment);
    var otherEnvironment = environment(games.findById(environment.getGameId()).orElseThrow());
    var otherTenant = new Tenant();
    otherTenant.setTenantKey("command-receipt-" + UUID.randomUUID());
    otherTenant.setName("Other tenant fixture");
    long foreignTenant = tenants.saveAndFlush(otherTenant).getId();
    String key = "command-receipt-" + UUID.randomUUID();
    String foreignKey = UUID.randomUUID().toString();
    String foreignEnvironmentKey = UUID.randomUUID().toString();
    String batchKey = UUID.randomUUID().toString();
    String remoteKey = UUID.randomUUID().toString();
    var selected = headers(token, environment);
    mvc.perform(get(COMMAND_RECEIPT).headers(selected).header("Idempotency-Key", key))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());

    var accepted = acceptedCommand(1L, environment, owner.getUsername(), key, "PLAYER_STATUS");
    long exactId = 9007199254741021L;
    jdbc.update("UPDATE operation_tasks SET id=? WHERE id=?", exactId, accepted.getId());
    acceptedCommand(foreignTenant, environment, owner.getUsername(), foreignKey, "PLAYER_KICK");
    acceptedCommand(1L, otherEnvironment, owner.getUsername(), foreignEnvironmentKey, "PLAYER_CHAT");
    acceptedCommand(1L, environment, owner.getUsername(), remoteKey, "REMOTE");
    var batchTask = acceptedCommand(1L, environment, owner.getUsername(), batchKey, "PLAYER_ITEM_GRANT");
    batchTask.setItemGrantBatchId(Long.parseLong(acceptedBatch(1L, environment, owner.getUsername(), UUID.randomUUID().toString())));
    tasks.saveAndFlush(batchTask);
    long taskCount = jdbc.queryForObject("SELECT count(*) FROM operation_tasks", Long.class);
    long receiptCount = jdbc.queryForObject("SELECT count(*) FROM idempotency_records", Long.class);
    long auditCount = jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action LIKE 'COMMAND_%'", Long.class);

    mvc.perform(get(COMMAND_RECEIPT).headers(selected).header("Idempotency-Key", key))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.taskId").value(Long.toString(exactId)))
        .andExpect(jsonPath("$.data.key").doesNotExist()).andExpect(jsonPath("$.data.payload").doesNotExist())
        .andExpect(result -> assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store"));
    for (String missing : java.util.List.of(foreignKey, foreignEnvironmentKey, batchKey, remoteKey,
        key.toUpperCase(java.util.Locale.ROOT), UUID.randomUUID().toString())) {
      mvc.perform(get(COMMAND_RECEIPT).headers(selected).header("Idempotency-Key", missing))
          .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
    }
    mvc.perform(get(COMMAND_RECEIPT).headers(headers(admin, environment)).header("Idempotency-Key", key))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
    mvc.perform(get(COMMAND_RECEIPT).header("Authorization", "Bearer " + token).header("Idempotency-Key", key))
        .andExpect(status().isBadRequest());
    jdbc.update("UPDATE resource_scopes SET enabled=false WHERE id=?", scope);
    mvc.perform(get(COMMAND_RECEIPT).headers(selected).header("Idempotency-Key", key)).andExpect(status().isForbidden());
    assertThat(jdbc.queryForObject("SELECT count(*) FROM operation_tasks", Long.class)).isEqualTo(taskCount);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_records", Long.class)).isEqualTo(receiptCount);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action LIKE 'COMMAND_%'", Long.class)).isEqualTo(auditCount);
  }

  private OperationTask acceptedCommand(long tenant, GameEnvironment scope, String owner, String key, String kind)
      throws Exception {
    var task = task(tenant, scope, kind, payload(CHARACTER));
    task.setOperatorName(owner);
    task.setOperationId("cmd-" + UUID.randomUUID());
    task.setIdempotencyKey(key);
    tasks.saveAndFlush(task);
    jdbc.update("""
        INSERT INTO idempotency_records(tenant_id,idempotency_key,operation_kind,request_hash,operation_id,status,target_count)
        VALUES(?,?,?,?,?,?,1)
        """, tenant, tenant + ":" + key, task.getCommandKey(), "a".repeat(64), task.getOperationId(), task.getStatus());
    return task;
  }

  private String acceptedBatch(long tenant, GameEnvironment scope, String owner, String key) {
    jdbc.update("""
        INSERT INTO player_item_grant_batches(tenant_id,game_id,environment_id,submitter,idempotency_key,request_hash,created_at)
        VALUES(?,?,?,?,?,?,CURRENT_TIMESTAMP)
        """, tenant, scope.getGameId(), scope.getId(), owner, key, "a".repeat(64));
    return jdbc.queryForObject("SELECT id FROM player_item_grant_batches WHERE tenant_id=? AND idempotency_key=?",
        Long.class, tenant, key).toString();
  }

  private long grantEnvironmentRead(User user, GameEnvironment target) {
    String key = "HISTORY_" + UUID.randomUUID();
    jdbc.update("INSERT INTO tenant_members(tenant_id,user_id,role,enabled) VALUES(1,?,'VIEWER',TRUE)", user.getId());
    Long member = jdbc.queryForObject("SELECT id FROM tenant_members WHERE tenant_id=1 AND user_id=?", Long.class, user.getId());
    jdbc.update("INSERT INTO roles(role_key,identity_key,tenant_id,display_name,built_in,enabled) VALUES(?,?,1,?,FALSE,TRUE)",
        key, "tenant:1:" + key, key);
    Long role = jdbc.queryForObject("SELECT id FROM roles WHERE tenant_id=1 AND role_key=?", Long.class, key);
    jdbc.update("INSERT INTO role_permissions(role_id,permission_id) SELECT ?,id FROM permissions WHERE permission_key IN ('players:read','command:read')", role);
    String scopeKey = target.getId().toString();
    jdbc.update("INSERT INTO resource_scopes(tenant_id,scope_type,scope_key,enabled) VALUES(1,'ENVIRONMENT',?,TRUE)", scopeKey);
    Long scope = jdbc.queryForObject("SELECT id FROM resource_scopes WHERE tenant_id=1 AND scope_type='ENVIRONMENT' AND scope_key=?",
        Long.class, scopeKey);
    jdbc.update("INSERT INTO member_role_assignments(tenant_member_id,role_id,scope_id,enabled) VALUES(?,?,?,TRUE)", member, role, scope);
    return scope;
  }

  private User user(String role) {
    var user = new User();
    user.setTenantId(1L); user.setUsername("history-" + UUID.randomUUID());
    user.setPassword(encoder.encode("History-fixture-9!")); user.setRole(role);
    return users.saveAndFlush(user);
  }

  private String login(User user) throws Exception {
    var response = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(Map.of("username", user.getUsername(), "password", "History-fixture-9!"))))
        .andExpect(status().isOk()).andReturn().getResponse();
    return json.readTree(response.getContentAsString()).path("data").path("token").asText();
  }

  private Game game() {
    var game = new Game();
    game.setTenantId(1L); game.setGameKey("history-" + UUID.randomUUID()); game.setName("History fixture");
    return games.saveAndFlush(game);
  }

  private GameEnvironment environment(Game game) {
    var environment = new GameEnvironment();
    environment.setTenantId(1L); environment.setGameId(game.getId());
    environment.setEnvironmentKey("env-" + UUID.randomUUID()); environment.setName("History fixture");
    return environments.saveAndFlush(environment);
  }

  private OperationTask task(long tenant, GameEnvironment target, String kind, String payload) {
    var task = new OperationTask();
    task.setTenantId(tenant); task.setGameId(target.getGameId()); task.setEnvironmentId(target.getId());
    task.setCommandKey("fixture.player.history"); task.setOperationKind(task.getCommandKey()); task.setExecutorKind(kind);
    task.setRequestPayload(payload); task.setStatus(OperationTask.MANUAL_REVIEW);
    task.setFailureClass("UNKNOWN"); task.setFailedItems(1);
    task.setResultMessage("fixture-private-reason");
    return tasks.saveAndFlush(task);
  }

  private String payload(String id) throws Exception {
    return json.writeValueAsString(Map.of("characterId", id, "reason", "fixture-private-reason"));
  }

  private JsonNode page(String token, GameEnvironment scope, String character, String before) throws Exception {
    return page(token, scope, character, before, null, null);
  }

  private JsonNode page(String token, GameEnvironment scope, String character, String before, String kind, String taskStatus)
      throws Exception {
    var request = get(HISTORY).headers(headers(token, scope)).param("characterId", character);
    if (before != null) request.param("beforeId", before);
    if (kind != null) request.param("kind", kind);
    if (taskStatus != null) request.param("status", taskStatus);
    return json.readTree(mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
        .path("data");
  }

  private static java.util.List<String> ids(JsonNode page) {
    var ids = new ArrayList<String>();
    page.path("items").forEach(row -> ids.add(row.path("taskId").asText()));
    return ids;
  }

  private static org.springframework.http.HttpHeaders headers(String token, GameEnvironment target) {
    var headers = new org.springframework.http.HttpHeaders();
    headers.setBearerAuth(token); headers.set("X-Game", target.getGameId().toString());
    headers.set("X-Environment", target.getId().toString());
    return headers;
  }
}
