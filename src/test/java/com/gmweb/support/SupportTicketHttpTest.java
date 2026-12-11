package com.gmweb.support;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationExceptionHandler;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Real H2/RBAC/transactions through MVC; authentication is explicitly installed, not a login-chain test. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:support-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.worker.scheduling.enabled=false"})
class SupportTicketHttpTest {
  @Autowired SupportTicketController controller;
  @Autowired SupportTicketService service;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users;
  @Autowired RoleRepository roles;
  @Autowired PermissionRepository permissions;
  @Autowired RolePermissionRepository grants;
  @Autowired PlayerRepository players;
  @Autowired PaymentTransactionRepository payments;
  @Autowired OperationTaskRepository tasks;
  @Autowired TenantRepository tenants;
  @Autowired FieldPolicyRepository fieldPolicies;
  MockMvc mvc;
  long role;
  String actor;
  long tenant;
  Player player;

  @BeforeEach void setup() {
    jdbc.update("DELETE FROM support_ticket_evidence");
    jdbc.update("DELETE FROM support_evidence_budgets");
    jdbc.update("DELETE FROM support_ticket_workflows");
    jdbc.update("DELETE FROM support_ticket_entries");
    jdbc.update("DELETE FROM support_tickets");
    jdbc.update("DELETE FROM audit_logs WHERE action LIKE 'SUPPORT_TICKET_%'");
    tenant = tenants.findByTenantKey("default").orElseThrow().getId();
    actor = "support-" + UUID.randomUUID().toString().substring(0, 8);
    Role r = new Role(); r.setRoleKey(actor); r.setIdentityKey("global:" + actor); r.setDisplayName(actor);
    role = roles.saveAndFlush(r).getId();
    for (String key : List.of("support:read", "support:write", "players:read", "payments:read", "command:read")) {
      RolePermission grant = new RolePermission(); grant.setRoleId(role);
      grant.setPermissionId(permissions.findByPermissionKeyAndEnabledTrue(key).orElseThrow().getId()); grants.saveAndFlush(grant);
    }
    User user = new User(); user.setTenantId(tenant); user.setUsername(actor); user.setRole(actor); user.setPassword("unused"); users.saveAndFlush(user);
    player = player(tenant, "account-" + actor);
    authenticate(tenant);
    mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new OperationExceptionHandler()).build();
  }

  @AfterEach void clear() { TenantContext.clear(); SecurityContextHolder.clearContext(); }

  @Test void creationIsIdempotentAndEntriesStateAndReopenAreDurable() throws Exception {
    var order = order(player, "tx-" + actor);
    OperationTask task = new OperationTask(); task.setTenantId(tenant); task.setOperationKind("COMMAND");
    task.setCommandKey("support-reference"); task.setStatus("MANUAL_REVIEW"); task.setRequestPayload("private-payload");
    task = tasks.saveAndFlush(task);
    var body = createBody(order.getTransactionId(), Long.toString(task.getId()));
    JsonNode first = postJson("/api/support-tickets", body, "create-request-001");
    String id = first.path("ticket").path("id").asText();
    assertThat(postJson("/api/support-tickets", body, "create-request-001").path("ticket").path("id").asText()).isEqualTo(id);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_tickets", Integer.class)).isEqualTo(1);
    assertThat(first.toString()).doesNotContain("private-payload");
    postJson("/api/support-tickets/" + id + "/entries", Map.of("body", "已联系玩家", "expectedVersion", "0"), "note-request-0001");
    var status = Map.of("body", "问题已处理", "expectedVersion", "1", "status", "RESOLVED");
    assertThat(postJson("/api/support-tickets/" + id + "/status", status, "status-request-01").path("ticket").path("version").asText()).isEqualTo("2");
    postJson("/api/support-tickets/" + id + "/status", status, "status-request-01");
    postJson("/api/support-tickets/" + id + "/status", Map.of("body", "玩家补充证据", "expectedVersion", "2", "status", "OPEN"), "status-request-02");
    assertThat(service.entries(id, "0", 20).items()).hasSize(3);
    assertThat(tasks.findById(task.getId()).orElseThrow().getStatus()).isEqualTo("MANUAL_REVIEW");
    mvc.perform(get("/api/support-tickets").param("status", "OPEN")).andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.data.items[0].id").value(id));
  }

  @Test void conflictsPreserveOriginalContentAndVersion() throws Exception {
    String id = postJson("/api/support-tickets", createBody(null, null), "create-request-001").path("ticket").path("id").asText();
    var other = new HashMap<>(createBody(null, null)); other.put("title", "另一个问题");
    request("/api/support-tickets", other, "create-request-001").andExpect(status().isConflict());
    postJson("/api/support-tickets/" + id + "/entries", Map.of("body", "第一条", "expectedVersion", "0"), "note-request-0001");
    request("/api/support-tickets/" + id + "/entries", Map.of("body", "并发旧版本", "expectedVersion", "0"), "note-request-0002").andExpect(status().isConflict());
    request("/api/support-tickets/" + id + "/status", Map.of("body", "第一条", "expectedVersion", "0", "status", "RESOLVED"), "note-request-0001").andExpect(status().isConflict());
    assertThat(service.detail(id).ticket().title()).isEqualTo("账号问题");
    assertThat(service.detail(id).ticket().version()).isEqualTo("1");
    assertThat(service.entries(id, "0", 20).items()).hasSize(1);
  }

  @Test void otherTenantAndWrongPlayerOrdersAreRejectedAndReadPermissionCannotWrite() throws Exception {
    Player otherPlayer = player(tenant, "other-" + actor);
    var wrongOrder = order(otherPlayer, "wrong-" + actor);
    request("/api/support-tickets", createBody(wrongOrder.getTransactionId(), null), "create-request-001").andExpect(status().isBadRequest());
    String id = postJson("/api/support-tickets", createBody(null, null), "create-request-002").path("ticket").path("id").asText();
    Tenant other = new Tenant(); other.setTenantKey(actor); other.setName(actor); other = tenants.saveAndFlush(other);
    authenticate(other.getId());
    // A matching local user/permission in the other tenant cannot read this ticket.
    User second = new User(); second.setTenantId(other.getId()); second.setUsername(actor + "-other"); second.setRole(actor); second.setPassword("unused"); users.saveAndFlush(second);
    var auth = new UsernamePasswordAuthenticationToken(second.getUsername(), "unused", List.of()); auth.setDetails(other.getId());
    SecurityContextHolder.getContext().setAuthentication(auth);
    mvc.perform(get("/api/support-tickets/" + id)).andExpect(status().isBadRequest());
    authenticate(tenant);
    revoke("support:write");
    mvc.perform(get("/api/support-tickets/" + id)).andExpect(status().isOk());
    request("/api/support-tickets/" + id + "/entries", Map.of("body", "forbidden", "expectedVersion", "0"), "note-request-0001").andExpect(status().isForbidden());
  }

  @Test void revokedSourcePermissionsHideLinkedFactsAndPreventNewLinks() throws Exception {
    var order = order(player, "private-order-" + actor);
    String id = postJson("/api/support-tickets", createBody(order.getTransactionId(), null), "create-request-001").path("ticket").path("id").asText();
    revoke("payments:read"); revoke("players:read");
    var detail = service.detail(id);
    assertThat(detail.links()).allMatch(link -> !link.available() && link.record().isEmpty());
    assertThat(json.writeValueAsString(detail)).doesNotContain(player.getAccountId(), order.getTransactionId());
    request("/api/support-tickets", createBody(null, null), "create-request-002").andExpect(status().isForbidden());
  }

  @Test void auditFailureRollsBackEntriesAndState() throws Exception {
    String id = postJson("/api/support-tickets", createBody(null, null), "create-request-001").path("ticket").path("id").asText();
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT ck_support_audit_test CHECK (action <> 'SUPPORT_TICKET_STATUS_CHANGED')");
    try {
      request("/api/support-tickets/" + id + "/status", Map.of("body", "无法提交的记录", "expectedVersion", "0", "status", "RESOLVED"), "status-request-01")
          .andExpect(result -> assertThat(result.getResponse().getStatus()).isBetween(400, 599));
      assertThat(service.detail(id).ticket().status()).isEqualTo("OPEN");
      assertThat(service.detail(id).ticket().version()).isEqualTo("0");
      assertThat(service.entries(id, "0", 20).items()).isEmpty();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='SUPPORT_TICKET_STATUS_CHANGED' AND target=?", Integer.class, id)).isZero();
    } finally {
      try (var connection = jdbc.getDataSource().getConnection()) {
        String product = connection.getMetaData().getDatabaseProductName();
        jdbc.execute("ALTER TABLE audit_logs DROP " + (product.equals("MySQL") ? "CHECK" : "CONSTRAINT") + " ck_support_audit_test");
      }
    }
  }

  @Test void strictJsonAndBigintValuesHaveNoCoercionOrRounding() throws Exception {
    jdbc.update("INSERT INTO players(id,tenant_id,account_id,nickname,status,level,gold) VALUES(9007199254740993,?,?,?,'ACTIVE',1,0)", tenant, "huge-" + actor, "huge");
    var body = new HashMap<>(createBody(null, null)); body.put("playerId", "9007199254740993");
    var result = postJson("/api/support-tickets", body, "create-request-001");
    assertThat(result.path("links").get(0).path("record").path("id").asText()).isEqualTo("9007199254740993");
    for (String input : List.of("{\"playerId\":9007199254740993,\"title\":\"x\",\"description\":\"\"}",
        "{\"playerId\":\"1\",\"title\":\"x\",\"title\":\"y\",\"description\":\"\"}",
        "{\"playerId\":\"9223372036854775808\",\"title\":\"x\",\"description\":\"\"}",
        "{\"playerId\":\"1\",\"title\":\"x\",\"description\":\"\",\"tenantId\":1}")) {
      mvc.perform(post("/api/support-tickets").header("Idempotency-Key", "invalid-request-01").contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isBadRequest());
    }
  }

  @Test void concurrentSameKeyCreatesOneTicketAndVersionCompetitionAppendsOnce() throws Exception {
    var form = new SupportTicketRequests.Create(Long.toString(player.getId()), null, null, "并发问题", "");
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      var a = pool.submit(() -> authenticated(() -> service.create(form, "concurrent-create-01").ticket().id()));
      var b = pool.submit(() -> authenticated(() -> service.create(form, "concurrent-create-01").ticket().id()));
      String id = a.get(20, TimeUnit.SECONDS); assertThat(b.get(20, TimeUnit.SECONDS)).isEqualTo(id);
      var gate = new CountDownLatch(1);
      Callable<Boolean> first = () -> authenticated(() -> { gate.await(); return attempt(id, "note-concurrent-01"); });
      Callable<Boolean> second = () -> authenticated(() -> { gate.await(); return attempt(id, "note-concurrent-02"); });
      var x = pool.submit(first); var y = pool.submit(second); gate.countDown();
      assertThat(List.of(x.get(20, TimeUnit.SECONDS), y.get(20, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
      assertThat(service.entries(id, "0", 20).items()).hasSize(1);
    } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
  }

  @Test void requestKeysAreCaseSensitiveOnBothDialects() throws Exception {
    var form = createBody(null, null);
    String first = postJson("/api/support-tickets", form, "request-key-lowercase").path("ticket").path("id").asText();
    String second = postJson("/api/support-tickets", form, "REQUEST-KEY-LOWERCASE").path("ticket").path("id").asText();
    assertThat(second).isNotEqualTo(first);
  }

  @Test void currentCommandScopeAndOrderSearchPolicyCannotBeBypassedByTicketLinks() throws Exception {
    var order = order(player, "search-" + actor);
    var task = new OperationTask(); task.setTenantId(tenant); task.setOperationKind("COMMAND");
    task.setCommandKey("support-scoped"); task.setStatus("MANUAL_REVIEW"); task = tasks.saveAndFlush(task);
    var form = createBody(order.getTransactionId(), Long.toString(task.getId()));
    String id = postJson("/api/support-tickets", form, "create-policy-001").path("ticket").path("id").asText();
    TenantContext.setGame(12345L); // Trusted scope context: does not match the stored command's scope.
    try {
      request("/api/support-tickets", form, "create-policy-002").andExpect(status().isForbidden());
      assertThat(service.detail(id).links()).filteredOn(link -> link.kind().equals("COMMAND")).allMatch(link -> !link.available());
    } finally { TenantContext.setGame(null); }
    var policy = new FieldPolicy(); policy.setTenantId(tenant); policy.setResourceKind("payment_transactions");
    policy.setFieldName("transactionId"); policy.setSearchPermission("payments:private-reference");
    policy = fieldPolicies.saveAndFlush(policy);
    try { request("/api/support-tickets", form, "create-policy-003").andExpect(status().isForbidden()); }
    finally { fieldPolicies.deleteById(policy.getId()); }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_tickets", Integer.class)).isEqualTo(1);
  }

  private boolean attempt(String id, String key) {
    try { service.change(id, new SupportTicketRequests.Change("0", "记录", null), key); return true; }
    catch (com.gmweb.web.OperationConflictException expected) { return false; }
  }
  private <T> T authenticated(Callable<T> action) throws Exception {
    authenticate(tenant);
    try { return action.call(); } finally { clear(); }
  }
  private void authenticate(long targetTenant) {
    TenantContext.set(targetTenant);
    var auth = new UsernamePasswordAuthenticationToken(actor, "unused", List.of()); auth.setDetails(targetTenant);
    SecurityContextHolder.getContext().setAuthentication(auth);
  }
  private void revoke(String key) {
    jdbc.update("DELETE FROM role_permissions WHERE role_id=? AND permission_id=?", role, permissions.findByPermissionKeyAndEnabledTrue(key).orElseThrow().getId());
  }
  private Player player(long owner, String account) {
    Player p = new Player(); p.setTenantId(owner); p.setAccountId(account); p.setNickname("玩家"); return players.saveAndFlush(p);
  }
  private PaymentTransaction order(Player owner, String tx) {
    PaymentTransaction order = new PaymentTransaction(); order.setTenantId(owner.getTenantId()); order.setPlayerId(owner.getAccountId());
    order.setTransactionId(tx); order.setAmount(new BigDecimal("12.3400")); order.setStatus("SUCCESS"); order.setTransactionTime(LocalDateTime.now());
    return payments.saveAndFlush(order);
  }
  private Map<String, Object> createBody(String order, String command) {
    Map<String, Object> form = new LinkedHashMap<>(); form.put("playerId", Long.toString(player.getId()));
    form.put("title", "账号问题"); form.put("description", "玩家反馈");
    if (order != null) form.put("orderTransactionId", order);
    if (command != null) form.put("commandTaskId", command);
    return form;
  }
  private org.springframework.test.web.servlet.ResultActions request(String path, Object value, String key) throws Exception {
    return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key).content(json.writeValueAsBytes(value)));
  }
  private JsonNode postJson(String path, Object value, String key) throws Exception {
    return json.readTree(request(path, value, key).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
  }
}
