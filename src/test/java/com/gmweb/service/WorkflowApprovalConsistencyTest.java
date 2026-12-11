package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.OutboxEvent;
import com.gmweb.repo.OutboxEventRepository;
import com.gmweb.repo.WorkflowInstanceRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = "outbox.worker.fixed-delay-ms=600000")
class WorkflowApprovalConsistencyTest {
  @Autowired WorkflowService workflows;
  @Autowired WorkflowInstanceRepository instances;
  @Autowired OutboxEventRepository events;
  @Autowired AuditService audit;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    String path = System.getenv("GM_PLATFORM_MYSQL");
    if (path == null || path.isBlank()) {
      properties.add("spring.datasource.url", () -> "jdbc:h2:mem:workflow-approval;MODE=MySQL;DB_CLOSE_DELAY=-1");
      return;
    }
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(path)));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    properties.add("spring.datasource.url", () -> descriptor.path("url").asText());
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @BeforeEach
  void context() { TenantContext.set(1L); }

  @AfterEach
  void clear() { TenantContext.clear(); }

  @Test
  void publishedVersionAndSubmissionInputsAreFrozen() {
    String key = key();
    var definition = Map.<String, Object>of("nodes", List.of(approval("review", 1)));
    var published = workflows.define(key, 1, definition, "issuer");
    assertThat(workflows.define(key, 1, definition, "issuer").getId()).isEqualTo(published.getId());
    assertThatThrownBy(() -> workflows.define(key, 1, Map.of("nodes", List.of(approval("review", 2))), "issuer"))
        .isInstanceOf(OperationConflictException.class);
    workflows.define(key, 2, Map.of("nodes", List.of(approval("review", 2))), "issuer");
    var instance = start(key, key, Map.of("gameId", 1, "amount", 8));
    assertThat(start(key, key, Map.of("amount", 8, "gameId", 1)).getId()).isEqualTo(instance.getId());
    assertThat(instance.getDefinitionHash()).isEqualTo(published.getDefinitionHash());
    assertThatThrownBy(() -> start(key, key, Map.of("gameId", 1, "amount", 9))).isInstanceOf(OperationConflictException.class);
    assertThatThrownBy(() -> workflows.start(key, 2, "fixture", "reference", key, "issuer", null, Map.of("gameId", 1, "amount", 8)))
        .isInstanceOf(OperationConflictException.class);
    assertThatThrownBy(() -> workflows.start(key, 1, "fixture", "reference", key, "other", null, Map.of("gameId", 1, "amount", 8)))
        .isInstanceOf(OperationConflictException.class);
    TenantContext.setGame(123L);
    try {
      assertThatThrownBy(() -> start(key, key, Map.of("gameId", 1, "amount", 8))).isInstanceOf(OperationConflictException.class);
    } finally {
      TenantContext.setGame(null);
    }
    var persisted = instances.findById(instance.getId()).orElseThrow();
    persisted.setVariablesJson("{\"gameId\":2,\"amount\":8}");
    instances.saveAndFlush(persisted);
    assertThatThrownBy(() -> workflows.decide(instance.getId(), true, "reviewer")).hasMessageContaining("changed after submission");
    assertThat(votes(instance.getId())).isZero();
  }

  @Test
  void sameActorCannotFillCountersignThresholdAndWorkersHandleTheEventOnce() throws Exception {
    long id = single(2);
    race(() -> workflows.decide(id, true, "first"), () -> workflows.decide(id, true, "first"));
    assertThat(votes(id)).isOne();
    assertThat(workflows.get(id).getStatus()).isEqualTo("PENDING");
    assertThat(events.findByTenantIdAndIdempotencyKey(1L, "workflow:execute:" + id)).isEmpty();
    workflows.decide(id, true, "second");
    OutboxEvent event = events.findByTenantIdAndIdempotencyKey(1L, "workflow:execute:" + id).orElseThrow();
    race(() -> { workflows.handleEvent(event); return null; }, () -> { workflows.handleEvent(event); return null; });
    assertThat(workflows.get(id).getStatus()).isEqualTo("SUCCEEDED");
    assertThat(workflows.taskList(id).get(0).getAttemptCount()).isOne();
    assertThat(audit.search(null, "WORKFLOW_EXECUTED", "" + id, null, null)).hasSize(1);
  }

  @Test
  void differentApproversVotingConcurrentlyAreBothCounted() throws Exception {
    long id = single(2);
    race(() -> workflows.decide(id, true, "first"), () -> workflows.decide(id, true, "second"));
    assertThat(votes(id)).isEqualTo(2);
    assertThat(workflows.get(id).getStatus()).isEqualTo("APPROVED");
    assertThat(audit.search(null, "WORKFLOW_APPROVED", "" + id, null, null)).hasSize(1);
  }

  @Test
  void staleApprovalCannotVoteOnTheFollowingNode() {
    String key = key();
    workflows.define(key, 1, Map.of("nodes", List.of(approval("first", 1), approval("second", 1))), "issuer");
    long id = start(key, key, Map.of()).getId();
    assertThat(workflows.decide(id, true, "reviewer", null, null, "first").getCurrentNode()).isEqualTo("second");
    assertThatThrownBy(() -> workflows.decide(id, true, "reviewer", null, null, "first"))
        .isInstanceOf(OperationConflictException.class);
    assertThat(workflows.taskList(id).get(1).getApprovalsReceived()).isZero();
    assertThat(workflows.decide(id, true, "reviewer", null, null, "second").getStatus()).isEqualTo("APPROVED");
  }

  @Test
  void expiredAndUnauthorizedApprovalsNeverEnqueueExecution() {
    String key = key();
    workflows.define(key, 1, Map.of("nodes", List.of(Map.of("key", "review", "type", "APPROVAL", "approvers", List.of("assigned")))), "issuer");
    var instance = start(key, key, Map.of());
    long id = instance.getId();
    assertThatThrownBy(() -> workflows.decide(id, true, "issuer")).hasMessageContaining("own workflow");
    assertThatThrownBy(() -> workflows.decide(id, true, "other")).isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> workflows.decide(id, true, "assigned", "fixture", "other", "review"))
        .isInstanceOf(AccessDeniedException.class);
    instance.setDeadlineAt(Instant.now().minusSeconds(1));
    instances.saveAndFlush(instance);
    assertThat(workflows.decide(id, true, "assigned").getStatus()).isEqualTo("EXPIRED");
    assertThat(workflows.taskList(id).get(0).getStatus()).isEqualTo("EXPIRED");
    assertThat(events.findByTenantIdAndIdempotencyKey(1L, "workflow:execute:" + id)).isEmpty();
  }

  @Test
  void graphExecutesOnlyTheSelectedPathAndPausesForItsApproval() {
    String key = key();
    workflows.define(key, 1, graph(
        Map.of("key", "entry", "type", "START", "next", "branch"),
        Map.of("key", "branch", "type", "CONDITION", "next", Map.of("true", "review", "false", "skip"),
            "condition", Map.of("field", "needsReview", "operator", "EQ", "value", true)),
        Map.of("key", "review", "type", "APPROVAL", "next", "finish"),
        Map.of("key", "finish", "type", "END"), Map.of("key", "skip", "type", "END")), "issuer");

    var selected = start(key, key + "-selected", Map.of("needsReview", true));
    assertThat(selected.getCurrentNode()).isEqualTo("review");
    assertThat(workflows.taskList(selected.getId()).stream().map(task -> task.getStatus()).toList())
        .containsExactly("SUCCEEDED", "SUCCEEDED", "PENDING", "WAITING");
    assertThatThrownBy(() -> start(key, key + "-selected", Map.of("needsReview", false)))
        .isInstanceOf(OperationConflictException.class);
    assertThat(workflows.decide(selected.getId(), true, "reviewer").getStatus()).isEqualTo("SUCCEEDED");
    assertThat(workflows.taskList(selected.getId()).stream().map(task -> task.getNodeKey()).toList())
        .containsExactly("entry", "branch", "review", "finish");
    assertThat(workflows.decide(selected.getId(), true, "reviewer").getStatus()).isEqualTo("SUCCEEDED");
    assertThat(audit.search(null, "WORKFLOW_EXECUTED", "" + selected.getId(), null, null)).hasSize(1);

    var skipped = start(key, key + "-skipped", Map.of("needsReview", "true"));
    assertThat(skipped.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(workflows.taskList(skipped.getId()).stream().map(task -> task.getNodeKey()).toList())
        .containsExactly("entry", "branch", "skip");
    var rejected = start(key, key + "-rejected", Map.of("needsReview", true));
    assertThat(workflows.decide(rejected.getId(), false, "reviewer").getStatus()).isEqualTo("REJECTED");
    assertThat(workflows.taskList(rejected.getId()).get(3).getStatus()).isEqualTo("WAITING");
  }

  @Test
  void graphRejectsCyclesMissingReferencesAndUnsupportedNodesBeforePublishing() {
    String key = key();
    var start = Map.<String, Object>of("key", "entry", "type", "START", "next", "node");
    assertThatThrownBy(() -> workflows.define(key, 1, graph(start, Map.of("key", "node", "type", "APPROVAL", "next", "entry")), "issuer"))
        .hasMessageContaining("cycle");
    assertThatThrownBy(() -> workflows.define(key, 1, graph(start, Map.of("key", "other", "type", "END")), "issuer"))
        .hasMessageContaining("unknown node");
    assertThatThrownBy(() -> workflows.define(key, 1, graph(start, Map.of("key", "node", "type", "WEBHOOK", "next", "end")), "issuer"))
        .hasMessageContaining("Unsupported workflow node type");
    assertThat(workflows.define(key, 1, graph(start,
        Map.of("key", "node", "type", "COMMAND", "next", "end", "commandKey", "fixture.command", "commandVersion", 0),
        Map.of("key", "end", "type", "END")), "issuer").getStatus()).isEqualTo("PUBLISHED");
  }

  @SafeVarargs
  private static Map<String, Object> graph(Map<String, Object>... nodes) {
    return Map.of("runtime", "GRAPH", "nodes", List.of(nodes));
  }

  private int votes(long id) { return workflows.taskList(id).get(0).getApprovalsReceived(); }

  private long single(int required) {
    String key = key();
    workflows.define(key, 1, Map.of("nodes", List.of(approval("review", required))), "issuer");
    return start(key, key, Map.of()).getId();
  }

  private com.gmweb.model.WorkflowInstance start(String key, String idem, Map<String, Object> input) {
    return workflows.start(key, 1, "fixture", "reference", idem, "issuer", null, input);
  }

  private static Map<String, Object> approval(String key, int required) {
    return Map.of("key", key, "type", "APPROVAL", "approvalsRequired", required);
  }

  private static String key() { return "flow-" + UUID.randomUUID(); }

  private static void race(Callable<?> first, Callable<?> second) throws Exception {
    var barrier = new CyclicBarrier(2);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var tasks = List.of(pool.submit(inTenant(first, barrier)), pool.submit(inTenant(second, barrier)));
      for (var task : tasks) task.get(20, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  private static Callable<Object> inTenant(Callable<?> action, CyclicBarrier barrier) {
    return () -> {
      TenantContext.set(1L);
      try {
        barrier.await(10, TimeUnit.SECONDS);
        return action.call();
      } finally {
        TenantContext.clear();
      }
    };
  }
}
