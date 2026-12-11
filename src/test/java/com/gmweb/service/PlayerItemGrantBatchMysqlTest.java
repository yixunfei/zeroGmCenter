package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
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
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.service.PlayerItemGrantBatchService.Confirmation;
import com.gmweb.service.PlayerItemGrantBatchService.Draft;
import com.gmweb.service.PlayerItemGrantBatchService.Preview;
import com.gmweb.service.PlayerItemGrantBatchService.Target;
import com.gmweb.web.OperationConflictException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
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

@EnabledIfEnvironmentVariable(named = "GM_EQ_BATCH_MYSQL", matches = ".+")
@SpringBootTest(properties = {"app.worker.scheduling.enabled=false", "app.scheduler.enabled=false"})
@AutoConfigureMockMvc
class PlayerItemGrantBatchMysqlTest {
  private static final String PATH = "/api/game-players/item-grant-batches";
  private static final String STAMP = "a".repeat(64);
  private static final String PASSWORD = "Batch-fixture-9!";
  private static String url;

  @Autowired MockMvc mvc;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired PasswordEncoder passwords;
  @Autowired GameRepository games;
  @Autowired GameEnvironmentRepository environments;
  @Autowired CommandDefinitionRepository definitions;
  @Autowired CommandEngineService commands;
  @SpyBean PlayerItemGrantCommand grant;
  @SpyBean ConnectorEndpointResolver endpoints;

  private String actor;
  private String token;
  private GameEnvironment environment;
  private CommandDefinition definition;
  private String key;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_EQ_BATCH_MYSQL"))));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    url = descriptor.path("url").asText();
    properties.add("spring.datasource.url", () -> url);
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @BeforeEach void setup() throws Exception {
    String unique = UUID.randomUUID().toString();
    actor = "batch-" + unique;
    key = "batch-key-" + unique;
    var user = new User();
    user.setUsername(actor);
    user.setTenantId(1L);
    user.setRole("ADMIN");
    user.setPassword(passwords.encode(PASSWORD));
    users.saveAndFlush(user);
    token = body(mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(Map.of("username", actor, "password", PASSWORD))))
        .andExpect(status().isOk()).andReturn()).path("data").path("token").asText();
    var game = new Game();
    game.setTenantId(1L);
    game.setGameKey(unique);
    game.setName("Concurrent grant fixture");
    Long gameId = games.saveAndFlush(game).getId();
    definition = new CommandDefinition();
    definition.setTenantId(1L);
    definition.setCommandKey("fixture.batch." + unique);
    definition.setName("Concurrent grant fixture");
    definition.setInputSchemaJson(json.writeValueAsString(PlayerItemGrantCommand.inputSchema()));
    definition.setTargetSpecJson("{\"kind\":\"PLAYER_ITEM_GRANT\"}");
    definition.setExecutorKind(PlayerItemGrantCommand.KIND);
    definition.setExecutorRef("fixture.remote");
    definition.setApprovalRequired(true);
    definition.setStatus("PUBLISHED");
    definition = definitions.saveAndFlush(definition);
    environment = new GameEnvironment();
    environment.setTenantId(1L);
    environment.setGameId(gameId);
    environment.setEnvironmentKey("dev");
    environment.setName("Concurrent grant fixture");
    environment.setPlayerItemGrantCommandKey(definition.getCommandKey());
    environment.setPlayerItemCatalogueBindingId(1L);
    environment.setPlayerItemGrantMaxQuantity(10);
    environment = environments.saveAndFlush(environment);
    doReturn(STAMP).when(endpoints).commandStamp(1L, "fixture.remote");
    doReturn(new PlayerItemGrantCommand.Preview("fixture", null)).when(grant).preview(any(), any());
  }

  @Test void overlappingIdenticalPostsReturnTheSameBatchAndChildren() throws Exception {
    var confirmation = confirmation("first confirmation");
    var attempts = race(confirmation, confirmation, "RoleA", false);
    assertThat(attempts.first().getResponse().getStatus()).isEqualTo(202);
    assertThat(attempts.second().getResponse().getStatus())
        .withFailMessage("the waiter should replay the accepted receipt, got %s",
            attempts.second().getResponse().getContentAsString()).isEqualTo(202);
    var first = body(attempts.first()).path("data");
    assertThat(body(attempts.second()).path("data")).isEqualTo(first);
    assertAcceptedOnce(first.path("id").asLong(), "first confirmation");
  }

  @Test void overlappingDifferentPostsRejectTheWaitersPayloadAsAnIdempotencyConflict() throws Exception {
    var attempts = race(confirmation("winner"), confirmation("changed reason"), "RoleA", false);
    assertThat(attempts.first().getResponse().getStatus()).isEqualTo(202);
    assertThat(attempts.second().getResponse().getStatus()).isEqualTo(409);
    assertThat(body(attempts.second()).path("error").path("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
    assertAcceptedOnce(body(attempts.first()).path("data").path("id").asLong(), "winner");
  }

  @Test void rolledBackOwnerLeavesNoPartialChildrenOrAuditAndTheWaiterMayAccept() throws Exception {
    var confirmation = confirmation("rollback control");
    var attempts = race(confirmation, confirmation, "RoleB", true);
    assertThat(attempts.first().getResponse().getStatus()).isEqualTo(409);
    assertThat(body(attempts.first()).path("message").asText()).contains("fixture rollback");
    assertThat(attempts.second().getResponse().getStatus()).isEqualTo(202);
    assertAcceptedOnce(body(attempts.second()).path("data").path("id").asLong(), "rollback control");
  }

  private Confirmation confirmation(String reason) throws Exception {
    var roles = List.of("RoleA", "RoleB");
    var draft = new Draft(roles, "00001", "item-1", STAMP, BigDecimal.valueOf(2), reason);
    var targets = new ArrayList<Target>();
    try (var context = new BackgroundExecutionContext(1L, environment.getGameId(), environment.getId(), actor)) {
      for (String role : roles) {
        var payload = Map.<String, Object>of("characterId", role, "characterRevision", "role-1",
            "environmentVersion", environment.getVersion(), "lookupStamp", STAMP, "itemId", draft.itemId(),
            "itemRevision", draft.itemRevision(), "catalogueStamp", STAMP, "quantity", 2, "reason", reason);
        var preview = commands.preview(definition.getCommandKey(), payload, definition.getVersion());
        assertThat(preview.get("valid")).isEqualTo(true);
        targets.add(new Target(role, "role-1", STAMP, environment.getVersion(), (String) preview.get("destinationStamp")));
      }
    }
    return new Confirmation(draft, new Preview(definition.getCommandKey(), definition.getVersion(), targets));
  }

  private Results race(Confirmation first, Confirmation second, String heldRole, boolean rollback) throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var held = new AtomicBoolean();
    doAnswer(call -> {
      Map<String, Object> payload = call.getArgument(1);
      if (heldRole.equals(payload.get("characterId")) && held.compareAndSet(false, true)) {
        entered.countDown();
        assertThat(release.await(35, TimeUnit.SECONDS)).isTrue();
        if (rollback) throw new OperationConflictException("fixture rollback");
      }
      return new PlayerItemGrantCommand.Preview("fixture", null);
    }).when(grant).preview(any(), any());
    var pool = Executors.newFixedThreadPool(2);
    try {
      var owner = pool.submit(() -> submit(first));
      assertThat(entered.await(15, TimeUnit.SECONDS)).as("owner reaches command preparation after its batch insert").isTrue();
      var waiter = pool.submit(() -> submit(second));
      awaitUniqueKeyWait(waiter);
      mvc.perform(get(PATH + "/receipt").headers(headers()).header("Idempotency-Key", key))
          .andExpect(status().isOk()).andExpect(jsonPath("$.data").doesNotExist());
      release.countDown();
      return new Results(owner.get(15, TimeUnit.SECONDS), waiter.get(15, TimeUnit.SECONDS));
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  private static void awaitUniqueKeyWait(Future<MvcResult> waiter) throws Exception {
    try (var observer = DriverManager.getConnection(url, "root", System.getenv("SPRING_FLYWAY_PASSWORD"));
        var statement = observer.prepareStatement("""
            SELECT EXISTS (SELECT 1 FROM performance_schema.data_lock_waits w
              JOIN performance_schema.data_locks l ON w.BLOCKING_ENGINE_LOCK_ID=l.ENGINE_LOCK_ID
              WHERE l.OBJECT_SCHEMA=DATABASE() AND l.OBJECT_NAME='player_item_grant_batches'
                AND l.INDEX_NAME='uk_item_grant_batch_key')
            """)) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
      do {
        try (var rows = statement.executeQuery()) {
          if (rows.next() && rows.getBoolean(1)) {
            System.out.println("Observed MySQL lock wait on uk_item_grant_batch_key");
            return;
          }
        }
        if (waiter.isDone())
          fail("waiter finished before a lock wait: " + waiter.get().getResponse().getContentAsString());
        Thread.sleep(25);
      } while (System.nanoTime() < deadline);
      fail("MySQL did not report a wait on the batch unique key");
    }
  }

  private void assertAcceptedOnce(long id, String reason) throws Exception {
    assertThat(jdbc.queryForObject("SELECT count(*) FROM player_item_grant_batches WHERE tenant_id=1 AND idempotency_key=?",
        Integer.class, key)).isEqualTo(1);
    assertThat(jdbc.queryForList("SELECT status FROM operation_tasks WHERE environment_id=? AND item_grant_batch_id=?",
        String.class, environment.getId(), id)).containsExactly("PENDING_APPROVAL", "PENDING_APPROVAL");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM operation_tasks WHERE environment_id=?",
        Integer.class, environment.getId())).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_records WHERE operation_kind=?",
        Integer.class, definition.getCommandKey())).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE operator=? AND action='ITEM_GRANT_BATCH_SUBMITTED'",
        Integer.class, actor)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE operator=? AND action='COMMAND_ACCEPTED'",
        Integer.class, actor)).isEqualTo(2);
    mvc.perform(get(PATH + "/receipt").headers(headers()).header("Idempotency-Key", key))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.batchId").value(Long.toString(id)));
    mvc.perform(get(PATH + "/" + id).headers(headers()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.targets[0].reason").value(reason));
  }

  private MvcResult submit(Confirmation confirmation) throws Exception {
    return mvc.perform(post(PATH).headers(headers()).header("Idempotency-Key", key)
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(confirmation))).andReturn();
  }

  private HttpHeaders headers() {
    var headers = new HttpHeaders();
    headers.setBearerAuth(token);
    headers.set("X-Game", environment.getGameId().toString());
    headers.set("X-Environment", environment.getId().toString());
    return headers;
  }

  private JsonNode body(MvcResult result) throws Exception {
    return json.readTree(result.getResponse().getContentAsString());
  }

  private record Results(MvcResult first, MvcResult second) {}
}
