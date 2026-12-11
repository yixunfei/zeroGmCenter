package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinPlan.Plan;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Review of D02's terminal paths; production and delivery fixtures remain unchanged. */
class JoinExecutorReviewV02Test {
  private JoinExecutorTest fixture;
  private Plan plan;
  private JoinDescribeResult evidence;

  @BeforeEach void prepare() throws Exception {
    fixture = new JoinExecutorTest();
    fixture.setUp();
    Method planned = JoinExecutorTest.class.getDeclaredMethod("planned", JoinType.class, String.class, int.class);
    planned.setAccessible(true);
    plan = (Plan) planned.invoke(fixture, JoinType.INNER, "player_id", 10);
    Method described = JoinExecutorTest.class.getDeclaredMethod("described", Plan.class);
    described.setAccessible(true);
    evidence = (JoinDescribeResult) described.invoke(fixture, plan);
  }

  @AfterEach void cleanup() { fixture.clearContext(); }

  @Test void successfulReadsThenRightRebindAtLeftCloseMustNameRight() throws Exception {
    Map<Long, AtomicLong> versions = field(fixture, "configVersions");
    onLeftClose(() -> versions.get(52L).incrementAndGet());
    JoinExecuteFailure failure = failure();
    assertClosedOnceAndSingleFailure();
    assertThat(failure.code()).isEqualTo("JOIN_REBINDED");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_TERMINAL);
    assertThat(failure.facts().rowQueries()).isEqualTo(2);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
  }

  @Test void terminalLeftStoreFailureMustNotHideRightRebind() throws Exception {
    Map<Long, AtomicLong> versions = field(fixture, "configVersions");
    DatasetCatalogService catalog = field(fixture, "catalog");
    onLeftClose(() -> {
      versions.get(52L).incrementAndGet();
      doThrow(new IllegalStateException("review-left-store-unavailable")).when(catalog).require(7L);
    });
    JoinExecuteFailure failure = failure();
    assertClosedOnceAndSingleFailure();
    assertThat(failure.facts().rowQueries()).isEqualTo(2);
    assertThat(failure.code()).isEqualTo("JOIN_REBINDED");
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
  }

  @Test void terminalLeftStoreFailureAloneRemainsSourceFailed() throws Exception {
    DatasetCatalogService catalog = field(fixture, "catalog");
    onLeftClose(() -> doThrow(new IllegalStateException("review-left-store-unavailable"))
        .when(catalog).require(7L));
    JoinExecuteFailure failure = failure();
    assertClosedOnceAndSingleFailure();
    assertThat(failure.code()).isEqualTo("JOIN_SOURCE_FAILED");
    assertThat(failure.failedSide()).isEqualTo(Side.LEFT);
  }

  /** H06-EXEC-FAILURE-TERMINAL-01 control: an ordinary terminal store failure of the other side never overwrites
   * the budget candidate the loop itself produced, and the left side still stays out of the call facts. */
  @Test void terminalStoreFailureMustNotOverrideTheBudgetCandidate() throws Exception {
    tightenBudget(1, 1);
    script(field(fixture, "rightSession"), build("1"), build("2"));
    DatasetCatalogService catalog = field(fixture, "catalog");
    doThrow(new IllegalStateException("review-left-store-unavailable")).when(catalog).require(7L);
    JoinExecuteFailure failure = failure();
    ConnectorSessions.Lease rightLease = field(fixture, "rightLease");
    verify(rightLease, times(1)).close();
    Integer closes = field(field(field(fixture, "rightSession"), "cursor"), "closes");
    assertThat(closes).isEqualTo(1);
    assertThat(failure.code()).isEqualTo("JOIN_BUDGET");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_BUILD);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.facts().scannedBuildRows()).isEqualTo(2);
    assertThat(failure.facts().side(Side.LEFT).leaseAttempts()).isZero();
    JoinAudit audit = field(fixture, "audit");
    verify(audit, times(1)).terminal(eq(JoinAudit.ACTION_FAILED), any(), anyString(), anyString());
  }

  /** H06-EXEC-FAILURE-TERMINAL-01 control: the shared deadline really crosses while the resources close, and the
   * final observable fact outranks the budget candidate the loop had already produced. */
  @Test void deadlineCrossedAtCloseTimeMustOutrankTheBudgetCandidate() throws Exception {
    tightenBudget(1, 1);
    Object session = field(fixture, "rightSession");
    script(session, build("1"), build("2"));
    AtomicBoolean closed = new AtomicBoolean();
    set(session, "onClose", (Runnable) () -> {
      try { Thread.sleep(400); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
      closed.set(true);
    });
    JoinExecutor executor = field(fixture, "executor");
    Throwable thrown = catchThrowable(() -> executor.execute(plan, evidence, Duration.ofMillis(200),
        new AtomicBoolean()));
    assertThat(thrown).isInstanceOf(JoinExecuteFailure.class);
    JoinExecuteFailure failure = (JoinExecuteFailure) thrown;
    assertThat(closed).isTrue();
    assertThat(failure.code()).isEqualTo("JOIN_TIMEOUT");
    assertThat(failure.state()).isEqualTo(JoinExecuteFailure.State.FAILED);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    JoinAudit audit = field(fixture, "audit");
    verify(audit, times(1)).terminal(eq(JoinAudit.ACTION_FAILED), any(), anyString(), anyString());
    verify(audit, never()).terminal(eq(JoinAudit.ACTION_COMPLETED), any(), anyString(), anyString());
  }

  @Test void cancelledAuditFailureEscapesUnchangedWithoutSecondTerminal() throws Exception {
    JoinAudit audit = field(fixture, "audit");
    RuntimeException original = new IllegalStateException("review-cancelled-audit-failure");
    doThrow(original).when(audit).terminal(eq(JoinAudit.ACTION_CANCELLED), any(), anyString(), anyString());
    JoinExecutor executor = field(fixture, "executor");
    Throwable thrown = catchThrowable(() -> executor.execute(plan, evidence, Duration.ofSeconds(30),
        new AtomicBoolean(true)));
    assertThat(thrown).isSameAs(original);
    verify(audit, times(1)).terminal(anyString(), any(), anyString(), anyString());
  }

  private JoinExecuteFailure failure() throws Exception {
    JoinExecutor executor = field(fixture, "executor");
    Throwable thrown = catchThrowable(() -> executor.execute(plan, evidence, Duration.ofSeconds(30),
        new AtomicBoolean()));
    assertThat(thrown).isInstanceOf(JoinExecuteFailure.class);
    return (JoinExecuteFailure) thrown;
  }

  private void assertClosedOnceAndSingleFailure() throws Exception {
    ConnectorSessions.Lease leftLease = field(fixture, "leftLease");
    ConnectorSessions.Lease rightLease = field(fixture, "rightLease");
    verify(leftLease, times(1)).close();
    verify(rightLease, times(1)).close();
    for (String session : new String[] {"leftSession", "rightSession"}) {
      Integer closes = field(field(field(fixture, session), "cursor"), "closes");
      assertThat(closes).isEqualTo(1);
    }
    JoinAudit audit = field(fixture, "audit");
    verify(audit, times(1)).terminal(eq(JoinAudit.ACTION_FAILED), any(), anyString(), anyString());
    verify(audit, never()).terminal(eq(JoinAudit.ACTION_COMPLETED), any(), anyString(), anyString());
  }

  private void onLeftClose(Runnable action) throws Exception {
    Object session = field(fixture, "leftSession");
    Field hook = session.getClass().getDeclaredField("onClose");
    hook.setAccessible(true);
    hook.set(session, action);
  }

  private void tightenBudget(long buildRows, long probeRows) throws Exception {
    Method withBudget = JoinExecutorTest.class.getDeclaredMethod("withBudget", Plan.class, long.class, long.class);
    withBudget.setAccessible(true);
    plan = (Plan) withBudget.invoke(null, plan, buildRows, probeRows);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> build(String key) throws Exception {
    Method build = JoinExecutorTest.class.getDeclaredMethod("build", String.class);
    build.setAccessible(true);
    return (Map<String, Object>) build.invoke(fixture, key);
  }

  private static void script(Object session, Object... rows) throws Exception {
    Method script = session.getClass().getDeclaredMethod("script", Object[].class);
    script.setAccessible(true);
    script.invoke(session, (Object) rows);
  }

  private static void set(Object owner, String name, Object value) throws Exception {
    Field field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(owner, value);
  }

  @SuppressWarnings("unchecked")
  private static <T> T field(Object owner, String name) throws Exception {
    Field field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return (T) field.get(owner);
  }
}
