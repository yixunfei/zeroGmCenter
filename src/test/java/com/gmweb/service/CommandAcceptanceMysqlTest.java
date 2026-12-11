package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.Game;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.User;
import com.gmweb.repo.CommandDefinitionRepository;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.web.OperationConflictException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@EnabledIfEnvironmentVariable(named = "GM_EQ_COMMAND_MYSQL", matches = ".+")
@SpringBootTest(properties = {"app.worker.scheduling.enabled=false", "app.scheduler.enabled=false"})
@AutoConfigureMockMvc
class CommandAcceptanceMysqlTest {
  private static final String RECEIPT = "/api/game-players/command-receipt";
  private static final String STAMP = "a".repeat(64);
  private static final String ENDPOINT = "connection:fixture#/player-status";
  private static final String PASSWORD = "Command-fixture-9!";
  private static String url;

  @Autowired MockMvc mvc;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired PasswordEncoder encoder;
  @Autowired GameRepository games;
  @Autowired GameEnvironmentRepository environments;
  @Autowired CommandDefinitionRepository definitions;
  @SpyBean PlayerStatusCommand playerStatus;
  @SpyBean ConnectorEndpointResolver endpoints;
  @SpyBean AuditService audit;

  private String actor;
  private HttpHeaders headers;
  private GameEnvironment environment;
  private CommandDefinition definition;
  private String key;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_EQ_COMMAND_MYSQL"))));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    url = descriptor.path("url").asText();
    properties.add("spring.datasource.url", () -> url);
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @BeforeEach void prepare() throws Exception {
    String suffix = UUID.randomUUID().toString();
    key = UUID.randomUUID().toString();
    actor = "acceptance-" + suffix;
    var user = new User();
    user.setUsername(actor);
    user.setTenantId(1L);
    user.setRole("ADMIN");
    user.setPassword(encoder.encode(PASSWORD));
    users.saveAndFlush(user);
    var login = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(Map.of("username", actor, "password", PASSWORD))))
        .andExpect(status().isOk()).andReturn();
    var game = new Game();
    game.setTenantId(1L);
    game.setGameKey(suffix);
    game.setName("Single command fixture");
    long gameId = games.saveAndFlush(game).getId();
    var command = new CommandDefinition();
    command.setTenantId(1L);
    command.setCommandKey("fixture.acceptance." + suffix);
    command.setName("Single command fixture");
    command.setInputSchemaJson(json.writeValueAsString(PlayerStatusCommand.inputSchema(PlayerModerationTarget.ACCOUNT)));
    command.setTargetSpecJson("{\"kind\":\"PLAYER_STATUS\"}");
    command.setExecutorKind(PlayerStatusCommand.KIND);
    command.setExecutorRef(ENDPOINT);
    command.setApprovalRequired(true);
    command.setRequiresPermission("players:write");
    command.setIdempotent(true);
    command.setRiskLevel("HIGH");
    command.setStatus("PUBLISHED");
    definition = definitions.saveAndFlush(command);
    var target = new GameEnvironment();
    target.setTenantId(1L);
    target.setGameId(gameId);
    target.setEnvironmentKey("dev");
    target.setName("Single command fixture");
    target.setPlayerStatusCommandKey(definition.getCommandKey());
    environment = environments.saveAndFlush(target);
    headers = new HttpHeaders();
    headers.setBearerAuth(body(login).path("data").path("token").asText());
    headers.set("X-Game", Long.toString(gameId));
    headers.set("X-Environment", environment.getId().toString());
    doReturn(STAMP).when(endpoints).commandStamp(1L, ENDPOINT);
    doReturn(new PlayerStatusCommand.Preview("Fixture observation", null)).when(playerStatus).preview(any(), any());
  }

  @Test void overlappingIdenticalSubmissionsReturnTheOriginalTask() throws Exception {
    var submission = preview("same reason");
    var result = race(submission, submission, false);
    String id = acceptedId(result.owner());
    assertThat(acceptedId(result.waiter())).isEqualTo(id);
    assertAcceptedOnce(id, "same reason");
  }

  @Test void overlappingDifferentSubmissionsReturnTheExistingIdempotencyConflict() throws Exception {
    var result = race(preview("winning reason"), preview("different reason"), false);
    String id = acceptedId(result.owner());
    assertThat(result.waiter().getResponse().getStatus()).isEqualTo(409);
    assertThat(body(result.waiter()).path("error").path("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
    assertAcceptedOnce(id, "winning reason");
  }

  @Test void rollbackLeavesNoPartialReceiptAndAllowsTheOtherRequestToAccept() throws Exception {
    var submission = preview("rollback control");
    var result = race(submission, submission, true);
    assertThat(result.owner().getResponse().getStatus()).isEqualTo(409);
    assertThat(body(result.owner()).path("message").asText()).contains("fixture rollback");
    assertAcceptedOnce(acceptedId(result.waiter()), "rollback control");
  }

  @Test void aTaskKeyWithoutAnAcceptedCommandReceiptPreservesTheOriginalDatabaseConflict() throws Exception {
    jdbc.update("""
        INSERT INTO operation_tasks(tenant_id, operation_kind, status, idempotency_key, operation_id)
        VALUES (1, 'fixture_existing_operation', 'SUCCEEDED', ?, ?)
        """, key, "fixture-" + key);
    var result = submit(preview("no receipt"));
    assertThat(result.getResponse().getStatus()).isEqualTo(409);
    assertThat(body(result).path("error").path("code").asText()).isEqualTo("DATA_CONFLICT");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_tasks WHERE command_key=?",
        Long.class, definition.getCommandKey())).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE target=?",
        Long.class, definition.getCommandKey())).isZero();
    mvc.perform(get(RECEIPT).headers(headers).header("Idempotency-Key", key))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
  }

  private Submission preview(String reason) throws Exception {
    var payload = Map.<String, Object>of(
        "characterId", "RoleA", "characterRevision", "role-1", "environmentVersion", environment.getVersion(),
        "lookupStamp", STAMP, "expectedState", "ACTIVE", "status", "BANNED", "reason", reason);
    MvcResult result = mvc.perform(post(commandPath() + "/preview").headers(headers)
        .param("version", Long.toString(definition.getVersion())).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(payload)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(true)).andReturn();
    String destination = body(result).path("data").path("destinationStamp").asText();
    assertThat(destination).hasSize(64);
    return new Submission(payload, destination);
  }

  private Results race(Submission first, Submission second, boolean rollback) throws Exception {
    var staged = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var firstAudit = new AtomicBoolean(true);
    doAnswer(call -> {
      var saved = call.callRealMethod();
      if (firstAudit.getAndSet(false)) {
        staged.countDown();
        assertThat(release.await(35, TimeUnit.SECONDS)).isTrue();
        if (rollback) throw new OperationConflictException("fixture rollback");
      }
      return saved;
    }).when(audit).record(eq(actor), eq("COMMAND_ACCEPTED"), eq(definition.getCommandKey()), any());
    var pool = Executors.newFixedThreadPool(2);
    try {
      var owner = pool.submit(() -> submit(first));
      assertThat(staged.await(15, TimeUnit.SECONDS)).as("owner stages its task, record and acceptance audit").isTrue();
      var waiter = pool.submit(() -> submit(second));
      awaitUniqueKeyWait(waiter);
      mvc.perform(get(RECEIPT).headers(headers).header("Idempotency-Key", key))
          .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
      release.countDown();
      return new Results(owner.get(15, TimeUnit.SECONDS), waiter.get(15, TimeUnit.SECONDS));
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  private void awaitUniqueKeyWait(Future<MvcResult> waiter) throws Exception {
    try (var observer = DriverManager.getConnection(url, "root", System.getenv("SPRING_FLYWAY_PASSWORD"));
        var statement = observer.prepareStatement("""
            SELECT EXISTS (SELECT 1 FROM performance_schema.data_lock_waits w
              JOIN performance_schema.data_locks l ON w.BLOCKING_ENGINE_LOCK_ID=l.ENGINE_LOCK_ID
              WHERE l.OBJECT_SCHEMA=DATABASE() AND l.OBJECT_NAME='operation_tasks'
                AND l.INDEX_NAME='uq_operation_task_idem' AND l.LOCK_DATA LIKE CONCAT('%', ?, '%'))
            """)) {
      statement.setString(1, key);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
      do {
        try (var rows = statement.executeQuery()) {
          if (rows.next() && rows.getBoolean(1)) {
            System.out.println("Observed MySQL lock wait on uq_operation_task_idem");
            return;
          }
        }
        if (waiter.isDone())
          fail("waiter finished before the required row lock: " + waiter.get().getResponse().getContentAsString());
        Thread.sleep(25);
      } while (System.nanoTime() < deadline);
      fail("MySQL did not report a wait on the command task's unique key");
    }
  }

  private MvcResult submit(Submission submission) throws Exception {
    return mvc.perform(post(commandPath()).headers(headers).header("Idempotency-Key", key)
        .header("X-Command-Destination", submission.destination()).param("version", Long.toString(definition.getVersion()))
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(submission.payload()))).andReturn();
  }

  private String acceptedId(MvcResult result) throws Exception {
    assertThat(result.getResponse().getStatus())
        .withFailMessage("Expected accepted receipt, got %s", result.getResponse().getContentAsString()).isEqualTo(202);
    var task = body(result).path("data");
    assertThat(task.path("status").asText()).isEqualTo("PENDING_APPROVAL");
    assertThat(task.path("idText").asText()).matches("[1-9][0-9]*");
    return task.path("idText").asText();
  }

  private void assertAcceptedOnce(String id, String reason) throws Exception {
    assertThat(jdbc.queryForList("""
        SELECT id, status, attempt_count, JSON_UNQUOTE(JSON_EXTRACT(request_payload, '$.reason')) AS reason
        FROM operation_tasks WHERE command_key=?
        """, definition.getCommandKey())).singleElement().satisfies(row -> {
          assertThat(row.get("id").toString()).isEqualTo(id);
          assertThat(row.get("status")).isEqualTo("PENDING_APPROVAL");
          assertThat(row.get("attempt_count")).isEqualTo(0);
          assertThat(row.get("reason")).isEqualTo(reason);
        });
    assertThat(jdbc.queryForObject("""
        SELECT COUNT(*) FROM idempotency_records r JOIN operation_tasks t ON t.operation_id=r.operation_id
        WHERE r.idempotency_key=? AND t.id=?
        """, Long.class, "1:" + key, Long.valueOf(id))).isEqualTo(1L);
    assertThat(jdbc.queryForList("SELECT action FROM audit_logs WHERE target=?", String.class, definition.getCommandKey()))
        .containsExactly("COMMAND_ACCEPTED");
    mvc.perform(get(RECEIPT).headers(headers).header("Idempotency-Key", key))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.taskId").value(id));
  }

  private JsonNode body(MvcResult result) throws Exception {
    return json.readTree(result.getResponse().getContentAsByteArray());
  }

  private String commandPath() {
    return "/api/commands/" + definition.getCommandKey();
  }

  private record Submission(Map<String, Object> payload, String destination) {}
  private record Results(MvcResult owner, MvcResult waiter) {}
}
