package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

/** V01 contract assertions migrated without weakening expected states. */
@SpringBootTest(properties = {"app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false"})
class ScheduledRecoveryReviewV01Test {
  @Autowired TenantRepository tenants;
  @Autowired ScheduledJobRepository jobs;
  @Autowired ScheduledJobRunRepository runs;
  @Autowired ScheduledJobClaimRepository claims;
  @Autowired CommandDefinitionRepository definitions;
  @Autowired OperationTaskRepository tasks;
  @Autowired CommandEngineService commands;
  @Autowired ScheduledJobService service;
  @Autowired ScheduledRunProtocol protocol;
  @Autowired ScheduledJobRecoveryService recovery;
  @MockBean com.gmweb.security.AuthorizationService authorization;
  private long tenant;

  @BeforeEach void setup() {
    tenant = tenants.findByTenantKey("default").orElseThrow().getId();
    TenantContext.set(tenant);
    when(authorization.has(any(), anyString())).thenReturn(true);
  }
  @AfterEach void clear() { TenantContext.clear(); }

  private ScheduledJob job(String type) {
    String key = "review-h08-" + UUID.randomUUID();
    if ("COMMAND".equals(type)) {
      CommandDefinition d = new CommandDefinition();
      d.setTenantId(tenant); d.setCommandKey(key); d.setName("review");
      d.setExecutorKind("OPERATION");
      d.setInputSchemaJson("{}"); d.setTargetSpecJson("{\"kind\":\"ALL\"}");
      d.setStatus("PUBLISHED"); d.setApprovalRequired(true);
      definitions.saveAndFlush(d);
    }
    ScheduledJob j = new ScheduledJob();
    j.setTenantId(tenant); j.setJobKey(key); j.setName("review");
    j.setTaskType(type); j.setTargetRef(key); j.setCronExpression("0 0 9 * * *");
    j.setTimezone("UTC"); j.setEnabled(true); j.setStatus(ScheduledJob.ACTIVE);
    j.setCreatedBy("reviewer"); j.setApprovalRequired(true);
    return jobs.saveAndFlush(j);
  }

  private ScheduledJobRun run(ScheduledJob job, String status) {
    ScheduledJobRun r = protocol.newRun(job, "review-" + UUID.randomUUID(), "reviewer", "old-owner");
    r.setStatus(status); r.setLeaseUntil(Instant.now().minusSeconds(5));
    return runs.saveAndFlush(r);
  }

  @Test void claimedOccurrenceMustActuallyExecuteAfterTakeover() {
    ScheduledJob j = job("COMMAND");
    ScheduledJobClaim c = new ScheduledJobClaim();
    c.setTenantId(tenant); c.setJobId(j.getId()); c.setDueAt(Instant.now().minusSeconds(180));
    c.setIdempotencyKey("review-claim-" + UUID.randomUUID());
    c.setState(ScheduledJobClaim.CLAIMED); c.setClaimOwner("crashed-owner");
    c.setClaimedAt(Instant.now().minusSeconds(180));
    c = claims.saveAndFlush(c);
    recovery.recoverClaimLedger();
    ScheduledJobClaim linked = claims.findById(c.getId()).orElseThrow();
    assertThat(linked.getState()).isEqualTo(ScheduledJobClaim.RUN_LINKED);
    ScheduledJobRun recovered = runs.findById(linked.getRunId()).orElseThrow();
    assertThat(recovered.getStatus()).as("T8a must hand its run to T2").isEqualTo(ScheduledJobRun.SUBMITTED);
    assertThat(recovered.getRelatedEntityId()).isNotNull();
  }

  @Test void submittingRefreshMustLeaveSubmittingOnDefiniteRejection() {
    ScheduledJob j = job("QUERY_REFRESH");
    ScheduledJobRun r = run(j, ScheduledJobRun.SUBMITTING);
    recovery.recoverRun(tenant, r.getId());
    ScheduledJobRun after = runs.findById(r.getId()).orElseThrow();
    assertThat(after.getFencingToken()).isEqualTo(2);
    assertThat(after.getStatus()).as("reclaimed refresh must reach query validation").isEqualTo(ScheduledJobRun.FAILED);
  }

  @Test void manualTriggerMustReturnItsCommittedRunState() {
    ScheduledJob j = job("COMMAND");
    ScheduledJobRun returned = service.trigger(j.getId(), "reviewer");
    ScheduledJobRun committed = runs.findById(returned.getId()).orElseThrow();
    assertThat(committed.getStatus()).isEqualTo(ScheduledJobRun.SUBMITTED);
    assertThat(returned.getStatus()).as("HTTP /run response must agree with durable state")
        .isEqualTo(committed.getStatus());
    assertThat(returned.getRelatedEntityId()).isEqualTo(committed.getRelatedEntityId());
  }

  private void uncertainChildMustBecomeUnknown(String childStatus) {
    ScheduledJob j = job("COMMAND");
    ScheduledJobRun r = run(j, ScheduledJobRun.SUBMITTING);
    OperationTask child = commands.submit(j.getTargetRef(), Map.of(), r.getIdempotencyKey(), true, "reviewer", true);
    child.setStatus(childStatus); tasks.saveAndFlush(child);
    protocol.settleWithChild(tenant, r.getId(), 1L,
        new ScheduledRunProtocol.ChildRef("COMMAND", child.getId()), "reviewer", true);
    recovery.recoverRun(tenant, r.getId());
    assertThat(runs.findById(r.getId()).orElseThrow().getStatus())
        .as("T7 must route " + childStatus + " to T9").isEqualTo(ScheduledJobRun.UNKNOWN);
  }

  @Test void manualReviewChildRequiresUnknown() { uncertainChildMustBecomeUnknown("MANUAL_REVIEW"); }
  @Test void deadLetterChildRequiresUnknown() { uncertainChildMustBecomeUnknown("DEAD_LETTER"); }
}
