package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.DataIntegrityViolationException;

/** Smallest D02 positives/negatives that the V01 suite does not already answer. */
@SpringBootTest(properties = {
    "app.scheduler.enabled=false",
    "app.scheduler.recovery.enabled=false",
    "app.scheduler.recovery.child-unknown-after=2"
})
class ScheduledRecoveryRepairD02Test {
  @Autowired TenantRepository tenants;
  @Autowired ScheduledJobRepository jobs;
  @Autowired ScheduledJobRunRepository runs;
  @Autowired ScheduledJobClaimRepository claims;
  @Autowired QueryDefinitionRepository queries;
  @Autowired CommandDefinitionRepository definitions;
  @Autowired ScheduledJobService service;
  @Autowired ScheduledRunProtocol protocol;
  @Autowired ScheduledJobRecoveryService recovery;
  @Autowired ExportJobService exports;
  @Autowired AuditLogRepository auditLogs;
  @MockBean com.gmweb.security.AuthorizationService authorization;
  private long tenant;

  @BeforeEach void setup() {
    tenant = tenants.findByTenantKey("default").orElseThrow().getId();
    TenantContext.set(tenant);
    when(authorization.has(any(), anyString())).thenReturn(true);
  }

  @AfterEach void clear() { TenantContext.clear(); org.springframework.security.core.context.SecurityContextHolder.clearContext(); }

  private ScheduledJob job(String type, String target, boolean enabled) {
    ScheduledJob j = new ScheduledJob();
    j.setTenantId(tenant); j.setJobKey("d02-" + UUID.randomUUID()); j.setName("d02");
    j.setTaskType(type); j.setTargetRef(target); j.setCronExpression("0 0 9 * * *");
    j.setTimezone("UTC"); j.setEnabled(enabled);
    j.setStatus(enabled ? ScheduledJob.ACTIVE : ScheduledJob.DISABLED);
    j.setCreatedBy("reviewer");
    return jobs.saveAndFlush(j);
  }

  private QueryDefinition published(String key) {
    QueryDefinition q = new QueryDefinition();
    q.setTenantId(tenant); q.setQueryKey(key); q.setName(key);
    q.setDefinitionJson("{\"fields\":[\"id\"]}"); q.setStatus("PUBLISHED");
    return queries.saveAndFlush(q);
  }

  @Test void refreshCancelBeforeRecoveryConvergesAndStaleTokenCannotSettle() {
    ScheduledJob j = job("QUERY_REFRESH", "missing-" + UUID.randomUUID(), false);
    ScheduledJobRun r = protocol.newRun(j, "d02-refresh-" + UUID.randomUUID(), "reviewer", "old");
    r.setStatus(ScheduledJobRun.SUBMITTING);
    r.setCancelRequested("stop-refresh");
    r.setLeaseUntil(Instant.now().minusSeconds(5));
    r = runs.saveAndFlush(r);
    recovery.recoverRun(tenant, r.getId());
    ScheduledJobRun after = runs.findById(r.getId()).orElseThrow();
    assertThat(after.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED);
    assertThat(after.getFencingToken()).isEqualTo(2);
    assertThat(after.getCancelRequested()).isEqualTo("stop-refresh");
    assertThat(after.getFinishedAt()).isNotNull();
    assertThat(runs.settleQueryRefresh(r.getId(), tenant, 1L, ScheduledJobRun.FAILED, "stale",
        Instant.now())).isZero();
    assertThat(runs.findById(r.getId()).orElseThrow().getStatus()).isEqualTo(ScheduledJobRun.CANCELLED);
  }

  @Test void disabledDefinitionIsMissedFromTheServiceEntry() {
    ScheduledJob j = job("COMMAND", "unused-" + UUID.randomUUID(), false);
    ScheduledJobClaim c = new ScheduledJobClaim();
    c.setTenantId(tenant); c.setJobId(j.getId()); c.setDueAt(Instant.now().minusSeconds(180));
    c.setIdempotencyKey("d02-miss-" + UUID.randomUUID());
    c.setState(ScheduledJobClaim.CLAIMED); c.setClaimOwner("crashed");
    c.setClaimedAt(Instant.now().minusSeconds(180));
    ScheduledJobClaim saved = claims.saveAndFlush(c);
    recovery.recoverClaimLedger();
    ScheduledJobClaim missed = claims.findById(saved.getId()).orElseThrow();
    assertThat(missed.getState()).isEqualTo(ScheduledJobClaim.MISSED);
    assertThat(missed.getRunId()).isNull();
    assertThat(auditLogs.findAll()).anyMatch(a ->
        "SCHED_RUN_MISSED".equals(a.getAction()) && a.getDetail().contains(saved.getIdempotencyKey()));
  }

  @Test void staleMarkFinishedIsRejectedAndCurrentTokenWritesFinishedAt() {
    ScheduledJob j = job("COMMAND", "none", false);
    ScheduledJobRun r = protocol.newRun(j, "d02-fin-" + UUID.randomUUID(), "reviewer", "owner");
    r.setStatus(ScheduledJobRun.FAILED);
    r = runs.saveAndFlush(r);
    assertThat(runs.markFinished(r.getId(), tenant, 9L, Instant.now(), ScheduledJobRun.TERMINAL)).isZero();
    assertThat(runs.findById(r.getId()).orElseThrow().getFinishedAt()).isNull();
    assertThat(runs.markFinished(r.getId(), tenant, 1L, Instant.now(), ScheduledJobRun.TERMINAL)).isEqualTo(1);
    assertThat(runs.findById(r.getId()).orElseThrow().getFinishedAt()).isNotNull();
  }

  @Test void manualResolveRequiresUnknownAnchorAndKeepsCancelIntent() {
    ScheduledJob j = job("COMMAND", "none", false);
    ScheduledJobRun r = protocol.newRun(j, "d02-unk-" + UUID.randomUUID(), "reviewer", "owner");
    r.setStatus(ScheduledJobRun.UNKNOWN);
    r.setCancelRequested("keep-me");
    r.setRelatedEntityType("COMMAND");
    r.setRelatedEntityId(1L);
    r = runs.saveAndFlush(r);
    var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("operator", null, java.util.List.of());
    auth.setDetails(tenant);
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
    ScheduledJobRun resolved = service.resolveUnknown(r.getId(), 1L, ScheduledJobRun.CANCELLED_WITH_CHILD, "operator", "checked child");
    assertThat(resolved.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(resolved.getCancelRequested()).isEqualTo("keep-me");
    assertThat(resolved.getErrorSummary()).contains("anchor=COMMAND:1:");
    assertThat(runs.resolveUnknown(r.getId(), tenant, 1L, ScheduledJobRun.FAILED, "again", Instant.now())).isZero();
  }

  @Test void sameKeyUniqueConflictRequeryReusesOneChild() throws Exception {
    String key = "d02-cmd-" + UUID.randomUUID();
    CommandDefinition d = new CommandDefinition();
    d.setTenantId(tenant); d.setCommandKey(key); d.setName("d02");
    d.setExecutorKind("OPERATION");
    d.setInputSchemaJson("{}"); d.setTargetSpecJson("{\"kind\":\"ALL\"}");
    d.setStatus("PUBLISHED"); d.setApprovalRequired(true);
    definitions.saveAndFlush(d);
    ScheduledJob j = job("COMMAND", key, false);
    String idem = "d02-p2-" + UUID.randomUUID();
    ScheduledJobRun r = protocol.newRun(j, idem, "reviewer", "old");
    r.setStatus(ScheduledJobRun.SUBMITTING);
    r.setCancelRequested("stop");
    r.setLeaseUntil(Instant.now().minusSeconds(5));
    r = runs.saveAndFlush(r);
    CountDownLatch probed = new CountDownLatch(1);
    CountDownLatch accepted = new CountDownLatch(1);
    AtomicReference<Throwable> error = new AtomicReference<>();
    protocol.setBeforeChildPersist(() -> {
      probed.countDown();
      try {
        if (!accepted.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("peer timeout");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    });
    long runId = r.getId();
    Thread recoveryThread = new Thread(() -> {
      TenantContext.set(tenant);
      try {
        recovery.recoverRun(tenant, runId);
      } catch (Throwable t) {
        error.set(t);
      } finally {
        TenantContext.clear();
      }
    });
    recoveryThread.start();
    try {
      assertThat(probed.await(5, TimeUnit.SECONDS)).isTrue();
      protocol.setBeforeChildPersist(null);
      protocol.submitChild(j, runId);
      accepted.countDown();
      recoveryThread.join(5000);
    } finally {
      protocol.setBeforeChildPersist(null);
      accepted.countDown();
      recoveryThread.join(1000);
    }
    ScheduledJobRun after = runs.findById(runId).orElseThrow();
    assertThat(error.get()).isNull();
    assertThat(after.getStatus()).isIn(ScheduledJobRun.CANCELLING, ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(after.getRelatedEntityId()).isNotNull();
    assertThat(after.getFencingToken()).isEqualTo(2);
    assertThat(after.getOwnerId()).startsWith("recovery:");
  }

  @Test void nestedAndTypedExportParametersDoNotCollide() {
    String nested = ExportJobService.requestFingerprint("q", Map.of("x", Map.of("y", 1)), "CSV", "actor");
    String flat = ExportJobService.requestFingerprint("q", Map.of("x", "1", "y", true), "CSV", "actor");
    String same = ExportJobService.requestFingerprint("q", Map.of("y", true, "x", "1"), "CSV", "actor");
    assertThat(nested).isNotEqualTo(flat);
    assertThat(flat).isEqualTo(same);
    assertThat(ExportJobService.canonicalRequest("q", Map.of("x", "a, y=b"), "CSV", "actor"))
        .isNotEqualTo(ExportJobService.canonicalRequest("q", Map.of("x", "a", "y", "b"), "CSV", "actor"));
  }
}
