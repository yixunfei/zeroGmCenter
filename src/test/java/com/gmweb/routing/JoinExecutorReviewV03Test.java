package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinPlan.Plan;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Independent D03 review: state changes inside the last terminal dependency read. */
class JoinExecutorReviewV03Test {
  private JoinExecutorTest fixture;
  private Plan plan;
  private JoinDescribeResult evidence;
  private final AtomicBoolean cancelled = new AtomicBoolean();
  private final AtomicBoolean terminalRead = new AtomicBoolean();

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

  @Test void cancellationDuringLastTerminalReadMustNotPublishComplete() throws Exception {
    installTerminalRead(() -> cancelled.set(true));
    requireFailure(Duration.ofSeconds(30), "JOIN_CANCELLED", JoinAudit.ACTION_CANCELLED);
  }

  @Test void deadlineDuringLastTerminalReadMustNotPublishComplete() throws Exception {
    installTerminalRead(() -> {
      try { Thread.sleep(2100); }
      catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(interrupted);
      }
    });
    requireFailure(Duration.ofSeconds(2), "JOIN_TIMEOUT", JoinAudit.ACTION_FAILED);
  }

  @Test void unchangedLastTerminalReadStillCompletes() throws Exception {
    installTerminalRead(() -> {});
    JoinExecutor executor = field(fixture, "executor");
    JoinExecuteResult result = executor.execute(plan, evidence, Duration.ofSeconds(30), cancelled);
    assertTerminalReadAndClosedResources();
    assertThat(result.state()).isEqualTo(JoinExecuteResult.STATE_COMPLETED);
    JoinAudit audit = field(fixture, "audit");
    verify(audit).terminal(eq(JoinAudit.ACTION_COMPLETED), any(), anyString(), anyString());
  }

  private void requireFailure(Duration window, String code, String action) throws Exception {
    JoinExecutor executor = field(fixture, "executor");
    JoinExecuteResult[] returned = new JoinExecuteResult[1];
    Throwable thrown = catchThrowable(() -> returned[0] = executor.execute(plan, evidence, window, cancelled));
    assertTerminalReadAndClosedResources();
    assertThat(thrown).withFailMessage("Expected %s after terminal read, but returned %s", code,
        returned[0] == null ? "no result" : returned[0].state()).isInstanceOf(JoinExecuteFailure.class);
    JoinExecuteFailure failure = (JoinExecuteFailure) thrown;
    assertThat(failure.code()).isEqualTo(code);
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_TERMINAL);
    assertThat(failure.facts().rowQueries()).isEqualTo(2);
    JoinAudit audit = field(fixture, "audit");
    verify(audit).terminal(eq(action), any(), anyString(), eq(code));
    verify(audit, never()).terminal(eq(JoinAudit.ACTION_COMPLETED), any(), anyString(), anyString());
  }

  private void installTerminalRead(Runnable event) throws Exception {
    DatasetCatalogService catalog = field(fixture, "catalog");
    Object original = catalog.require(7L);
    Object session = field(fixture, "leftSession");
    Field close = session.getClass().getDeclaredField("onClose");
    close.setAccessible(true);
    close.set(session, (Runnable) () -> doAnswer(invocation -> {
      terminalRead.set(true);
      event.run();
      return original;
    }).when(catalog).require(7L));
  }

  private void assertTerminalReadAndClosedResources() throws Exception {
    assertThat(terminalRead).isTrue();
    for (String side : new String[] {"left", "right"}) {
      ConnectorSessions.Lease lease = field(fixture, side + "Lease");
      verify(lease, times(1)).close();
      Integer closes = field(field(field(fixture, side + "Session"), "cursor"), "closes");
      assertThat(closes).isEqualTo(1);
    }
    JoinAudit audit = field(fixture, "audit");
    verify(audit, times(1)).terminal(anyString(), any(), anyString(), anyString());
  }

  @SuppressWarnings("unchecked")
  private static <T> T field(Object owner, String name) throws Exception {
    Field field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return (T) field.get(owner);
  }
}
