package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.DataConnector;
import com.gmweb.datasource.VerifiedCursorException;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinPlan.Plan;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.mockito.InOrder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Independent review counterexamples; reuses delivery setup without changing its fixture or production code. */
class JoinExecutorReviewV01Test {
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

  @Test void completedAuditFailureMustEscapeUnchangedWithoutSecondTerminal() throws Exception {
    JoinAudit audit = field(fixture, "audit");
    RuntimeException original = new IllegalStateException("review-audit-failure");
    doThrow(original).when(audit).terminal(eq(JoinAudit.ACTION_COMPLETED), any(), anyString(), anyString());
    Throwable thrown = catchThrowable(this::execute);
    verify(audit, never()).terminal(eq(JoinAudit.ACTION_FAILED), any(), anyString(), anyString());
    assertThat(thrown).isSameAs(original);
  }

  @Test void startedAuditFailureMustEscapeUnchangedWithoutFailureTerminal() throws Exception {
    JoinAudit audit = field(fixture, "audit");
    RuntimeException original = new IllegalStateException("review-started-failure");
    doThrow(original).when(audit).started(any());
    Throwable thrown = catchThrowable(this::execute);
    verify(audit, never()).terminal(anyString(), any(), anyString(), anyString());
    assertThat(thrown).isSameAs(original);
  }

  @Test void postDispatchGuardMustPreserveOneRealDispatch() throws Exception {
    ConnectorSessions.Lease lease = field(fixture, "rightLease");
    DataConnector.Session session = mock(DataConnector.Session.class);
    when(lease.session()).thenReturn(session);
    when(session.openVerifiedCursor(any(), anyList(), anyList(), any())).thenAnswer(call -> {
      // Model executeQuery having occurred, then configuration changing before the return guard.
      changeRightVersion();
      try { ((Runnable) call.getArgument(3)).run(); }
      catch (RuntimeException refusal) {
        refusal.addSuppressed(new VerifiedCursorException(VerifiedCursorException.Reason.DISPATCH_FAILED, true));
        throw refusal;
      }
      throw new AssertionError("guard must reject changed configuration");
    });
    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(this::execute);
    assertThat(failure.code()).isEqualTo("JOIN_REBINDED");
    verify(lease).close();
    assertThat(failure.facts().side(Side.RIGHT).dispatches()).isEqualTo(1);
    assertThat(failure.facts().side(Side.RIGHT).rowQueries()).isEqualTo(1);
  }

  @Test void incompleteReadThenCloseTimeRebindMustUseTerminalPriority() throws Exception {
    Object session = field(fixture, "rightSession");
    set(session, "confirmsCompleteRead", false);
    set(session, "onClose", (Runnable) () -> {
      try { changeRightVersion(); } catch (Exception failure) { throw new RuntimeException(failure); }
    });
    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(this::execute);
    assertThat(failure.code()).isEqualTo("JOIN_REBINDED");
  }

  @Test void wrongKeyValueChannelMustUseTheDeclaredContractCode() throws Exception {
    Object session = field(fixture, "rightSession");
    Method script = session.getClass().getDeclaredMethod("script", Object[].class);
    script.setAccessible(true);
    script.invoke(session, (Object) new Object[] {Map.of("reward_player_id", 123,
        "reward_name", "name", "reward_tag", "tag")});
    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(this::execute);
    assertThat(failure.facts().scannedBuildRows()).isEqualTo(1);
    assertThat(failure.code()).isEqualTo("JOIN_CONTRACT_MISMATCH");
    assertThat(failure.state()).isEqualTo(JoinExecuteFailure.State.FAILED);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_BUILD);
    JoinAudit audit = field(fixture, "audit");
    verify(audit).terminal(eq(JoinAudit.ACTION_FAILED), any(), eq("RIGHT"), eq("JOIN_CONTRACT_MISMATCH"));
  }

  /** H06-EXEC-AUDIT-EXIT-01 control: a FAILED terminal write failure escapes as itself, with no second terminal. */
  @Test void failedAuditFailureMustEscapeUnchangedWithoutSecondTerminal() throws Exception {
    Object session = field(fixture, "rightSession");
    set(session, "confirmsCompleteRead", false);
    JoinAudit audit = field(fixture, "audit");
    RuntimeException original = new IllegalStateException("review-failed-audit-failure");
    doThrow(original).when(audit).terminal(eq(JoinAudit.ACTION_FAILED), any(), anyString(), anyString());
    Throwable thrown = catchThrowable(this::execute);
    assertThat(thrown).isSameAs(original);
    verify(audit, times(1)).terminal(anyString(), any(), anyString(), anyString());
    verify(audit, never()).terminal(eq(JoinAudit.ACTION_COMPLETED), any(), anyString(), anyString());
  }

  /** H06-EXEC-AUDIT-EXIT-01 / KEY-FAILURE-CODE-01 control: a legal STRING channel succeeds; started once, both
   * leases closed, then exactly one completed terminal - published after the closes. */
  @Test void legalStringKeyChannelCompletesWithClosedResourcesBeforeOneCompletedAudit() throws Exception {
    script(field(fixture, "rightSession"), build("1"));
    script(field(fixture, "leftSession"), probe("1"));
    JoinExecuteResult result = execute();
    assertThat(result.state()).isEqualTo(JoinExecuteResult.STATE_COMPLETED);
    JoinAudit audit = field(fixture, "audit");
    ConnectorSessions.Lease rightLease = field(fixture, "rightLease");
    ConnectorSessions.Lease leftLease = field(fixture, "leftLease");
    InOrder order = inOrder(audit, rightLease, leftLease);
    order.verify(audit).started(any());
    order.verify(rightLease).close();
    order.verify(leftLease).close();
    order.verify(audit).terminal(eq(JoinAudit.ACTION_COMPLETED), any(), any(), eq("COMPLETE"));
    verify(audit, never()).terminal(eq(JoinAudit.ACTION_FAILED), any(), anyString(), anyString());
  }

  /** H06-EXEC-FAILURE-TERMINAL-01: a close-time revocation outranks an incompleteness, keeping the right side. */
  @Test void incompleteReadThenCloseTimeRevokeMustUseTerminalPriority() throws Exception {
    Object session = field(fixture, "rightSession");
    set(session, "confirmsCompleteRead", false);
    set(session, "onClose", (Runnable) () -> {
      try { revokeGrant(); } catch (Exception failure) { throw new RuntimeException(failure); }
    });
    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(this::execute);
    assertThat(failure.code()).isEqualTo("JOIN_REVOKED");
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
  }

  /** H06-EXEC-FAILURE-TERMINAL-01: budget outranks a close-time re-bind. */
  @Test void budgetFailureThenCloseTimeRebindMustStayBudget() throws Exception {
    tightenBudget(5, 5);
    Object session = field(fixture, "rightSession");
    script(session, build("1"), build("2"), build("3"), build("4"), build("5"), build("6"));
    set(session, "onClose", (Runnable) () -> {
      try { changeRightVersion(); } catch (Exception failure) { throw new RuntimeException(failure); }
    });
    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(this::execute);
    assertThat(failure.code()).isEqualTo("JOIN_BUDGET");
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
  }

  /** H06-EXEC-FAILURE-TERMINAL-01: cancellation at close time outranks the close-time re-bind. */
  @Test void cancelAtCloseTimeOutranksCloseTimeRebind() throws Exception {
    Object session = field(fixture, "rightSession");
    set(session, "confirmsCompleteRead", false);
    AtomicBoolean cancelled = new AtomicBoolean();
    set(session, "onClose", (Runnable) () -> {
      cancelled.set(true);
      try { changeRightVersion(); } catch (Exception failure) { throw new RuntimeException(failure); }
    });
    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(() -> execute(cancelled));
    assertThat(failure.code()).isEqualTo("JOIN_CANCELLED");
  }

  /** H06-EXEC-FAILURE-TERMINAL-01 control: the close ran, the review found nothing, the incompleteness stands. */
  @Test void incompleteReadWithCleanCloseKeepsInputIncomplete() throws Exception {
    Object session = field(fixture, "rightSession");
    set(session, "confirmsCompleteRead", false);
    AtomicBoolean closed = new AtomicBoolean();
    set(session, "onClose", (Runnable) () -> closed.set(true));
    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(this::execute);
    assertThat(closed).isTrue();
    assertThat(failure.code()).isEqualTo("JOIN_INPUT_INCOMPLETE");
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
  }

  /** H06-EXEC-FAILURE-TERMINAL-01 / KEY-FAILURE-CODE-01 control: an ordinary source exception is never rewritten
   * as a contract failure, and the post-close review does not invent one either. */
  @Test void ordinarySourceFailureWithCleanCloseKeepsSourceFailed() throws Exception {
    Object session = field(fixture, "rightSession");
    script(session, build("1"), new IllegalStateException("driver refused the last fetch"));
    AtomicBoolean closed = new AtomicBoolean();
    set(session, "onClose", (Runnable) () -> closed.set(true));
    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(this::execute);
    assertThat(closed).isTrue();
    assertThat(failure.code()).isEqualTo("JOIN_SOURCE_FAILED");
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    JoinAudit audit = field(fixture, "audit");
    verify(audit).terminal(eq(JoinAudit.ACTION_FAILED), any(), eq("RIGHT"), eq("JOIN_SOURCE_FAILED"));
  }

  private JoinExecuteResult execute() throws Exception { return execute(new AtomicBoolean()); }

  private JoinExecuteResult execute(AtomicBoolean cancelled) throws Exception {
    JoinExecutor executor = field(fixture, "executor");
    return executor.execute(plan, evidence, Duration.ofSeconds(30), cancelled);
  }

  private void tightenBudget(long buildRows, long probeRows) throws Exception {
    Method withBudget = JoinExecutorTest.class.getDeclaredMethod("withBudget", Plan.class, long.class, long.class);
    withBudget.setAccessible(true);
    plan = (Plan) withBudget.invoke(null, plan, buildRows, probeRows);
  }

  private void revokeGrant() throws Exception {
    Method revoke = JoinExecutorTest.class.getDeclaredMethod("revokeGrant");
    revoke.setAccessible(true);
    revoke.invoke(fixture);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> build(String key) throws Exception {
    Method build = JoinExecutorTest.class.getDeclaredMethod("build", String.class);
    build.setAccessible(true);
    return (Map<String, Object>) build.invoke(fixture, key);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> probe(String key) throws Exception {
    Method probe = JoinExecutorTest.class.getDeclaredMethod("probe", String.class);
    probe.setAccessible(true);
    return (Map<String, Object>) probe.invoke(fixture, key);
  }

  private static void script(Object session, Object... rows) throws Exception {
    Method script = session.getClass().getDeclaredMethod("script", Object[].class);
    script.setAccessible(true);
    script.invoke(session, (Object) rows);
  }

  private void changeRightVersion() throws Exception {
    Map<Long, AtomicLong> versions = field(fixture, "configVersions");
    versions.get(52L).incrementAndGet();
  }

  @SuppressWarnings("unchecked")
  private static <T> T field(Object owner, String name) throws Exception {
    Field field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return (T) field.get(owner);
  }

  private static void set(Object owner, String name, Object value) throws Exception {
    Field field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(owner, value);
  }
}
