package com.gmweb.routing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.queryexecution.ExecutionPermits;
import com.gmweb.routing.JoinContract.JoinInputRef;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinPlan.BudgetSpec;
import com.gmweb.routing.JoinPlan.Plan;
import com.gmweb.routing.JoinPlan.SidePlan;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class JoinQueryServiceTest {
  private static final UUID REQUEST_ID = UUID.randomUUID();
  private static final String ACTOR = "reader";
  private static final JoinRequest REQUEST = new JoinRequest(JoinType.INNER,
      new JoinInputRef(10L, 0L, List.of("id")), new JoinInputRef(11L, 1L, List.of("id")), 2);

  private final JoinPlanner planner = mock(JoinPlanner.class);
  private final JoinDescriber describer = mock(JoinDescriber.class);
  private final JoinExecutor executor = mock(JoinExecutor.class);
  private final JoinAudit audit = mock(JoinAudit.class);
  private final ExecutionPermits permits = mock(ExecutionPermits.class);
  private final Runnable release = mock(Runnable.class);
  private final JoinQueryService service = new JoinQueryService(planner, describer, executor, audit, permits);
  private final Plan plan = new Plan("mjoin-fixture", "PLANNED", JoinType.INNER, 2, List.of(),
      BudgetSpec.initial(2, 10, 10), side(10, 0), side(11, 1), "digest", Instant.now());

  @BeforeEach void setup() {
    TenantContext.set(4L);
    when(permits.acquire()).thenReturn(release);
    when(planner.plan(REQUEST)).thenReturn(plan);
  }

  @AfterEach void clearTenant() { TenantContext.clear(); }

  @Test void startsAuditBeforeDescribeAndUsesOneBudgetThroughExecution() {
    var evidence = mock(JoinDescribeResult.class);
    var result = mock(JoinExecuteResult.class);
    when(describer.describe(eq(plan), any(MultiTargetDescribeBudget.class))).thenReturn(evidence);
    when(executor.executeStarted(eq(plan), eq(evidence), any())).thenReturn(result);

    assertThat(service.execute(REQUEST_ID, ACTOR, REQUEST)).isSameAs(result);

    var order = inOrder(audit, describer, executor, release);
    var started = ArgumentCaptor.forClass(JoinExecuteFailure.Facts.class);
    var budget = ArgumentCaptor.forClass(MultiTargetDescribeBudget.class);
    order.verify(audit).started(started.capture());
    order.verify(describer).describe(eq(plan), budget.capture());
    order.verify(executor).executeStarted(eq(plan), eq(evidence), same(budget.getValue()));
    order.verify(release).run();
    assertThat(started.getValue().fieldsCalls()).isZero();
    assertThat(started.getValue().rowQueries()).isZero();
    assertThat(service.cancel(REQUEST_ID, ACTOR)).isFalse();
  }

  @Test void describeRejectionAuditsItsRealCallsAndReleasesThePermit() {
    var rejected = JoinDescribeFailure.of(JoinDescribeFailure.Code.CONTRACT_MISMATCH,
        plan.joinId(), Side.RIGHT, 2, 2, 0, 100, List.of(), null);
    when(describer.describe(eq(plan), any(MultiTargetDescribeBudget.class))).thenThrow(rejected);

    assertThatThrownBy(() -> service.execute(REQUEST_ID, ACTOR, REQUEST)).isSameAs(rejected);

    var terminal = ArgumentCaptor.forClass(JoinExecuteFailure.Facts.class);
    verify(audit).terminal(eq(JoinAudit.ACTION_REJECTED), terminal.capture(), eq("RIGHT"), eq("JOIN_CONTRACT_MISMATCH"));
    assertThat(terminal.getValue().fieldsCalls()).isEqualTo(2);
    assertThat(terminal.getValue().leaseAttempts()).isEqualTo(2);
    assertThat(terminal.getValue().rowQueries()).isZero();
    verifyNoInteractions(executor);
    verify(release).run();
    assertThat(service.cancel(REQUEST_ID, ACTOR)).isFalse();
  }

  @Test void onlyTheSameTenantAndActorCanCancelTheLiveRun() throws Exception {
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var cancelled = JoinDescribeFailure.of(JoinDescribeFailure.Code.CANCELLED,
        plan.joinId(), Side.LEFT, 0, 0, 0, 0, List.of(), null);
    when(describer.describe(eq(plan), any(MultiTargetDescribeBudget.class))).thenAnswer(call -> {
      entered.countDown();
      assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(call.<MultiTargetDescribeBudget>getArgument(1).cancelled()).isTrue();
      throw cancelled;
    });
    var future = CompletableFuture.supplyAsync(() -> {
      TenantContext.set(4L);
      try {
        service.execute(REQUEST_ID, ACTOR, REQUEST);
        return null;
      } catch (JoinDescribeFailure failure) {
        return failure;
      } finally {
        TenantContext.clear();
      }
    });

    try {
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(service.cancel(REQUEST_ID, "foreign")).isFalse();
      TenantContext.set(5L);
      assertThat(service.cancel(REQUEST_ID, ACTOR)).isFalse();
      TenantContext.set(4L);
      assertThat(service.cancel(REQUEST_ID, ACTOR)).isTrue();
    } finally {
      resume.countDown();
    }
    assertThat(future.get(5, TimeUnit.SECONDS)).isSameAs(cancelled);
    assertThat(service.cancel(REQUEST_ID, ACTOR)).isFalse();
    verify(audit).terminal(eq(JoinAudit.ACTION_CANCELLED), any(), eq("LEFT"), eq("JOIN_CANCELLED"));
    verify(release).run();
  }

  private static SidePlan side(long question, long version) {
    SidePlan side = mock(SidePlan.class);
    when(side.questionId()).thenReturn(question);
    when(side.questionVersion()).thenReturn(version);
    when(side.timeoutSeconds()).thenReturn(10);
    return side;
  }
}
