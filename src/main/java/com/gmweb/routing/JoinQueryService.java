package com.gmweb.routing;

import com.gmweb.queryexecution.ExecutionPermits;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinExecuteFailure.Facts;
import com.gmweb.routing.JoinPlan.Plan;
import com.gmweb.security.TenantContext;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Service;

/** Runs the saved-query join through one admission, deadline and audit lifecycle. */
@Service
public class JoinQueryService {
  private static final Duration REQUEST_WINDOW = Duration.ofSeconds(30);

  private record RequestKey(long tenant, String actor, UUID requestId) {}

  static final class Busy extends RuntimeException {
    Busy() { super("关联查询并发达到上限或请求仍在执行，请稍后重试"); }
  }

  private final ConcurrentHashMap<RequestKey, AtomicBoolean> active = new ConcurrentHashMap<>();
  private final JoinPlanner planner;
  private final JoinDescriber describer;
  private final JoinExecutor executor;
  private final JoinAudit audit;
  private final ExecutionPermits permits;

  public JoinQueryService(JoinPlanner planner, JoinDescriber describer, JoinExecutor executor,
      JoinAudit audit, ExecutionPermits permits) {
    this.planner = planner;
    this.describer = describer;
    this.executor = executor;
    this.audit = audit;
    this.permits = permits;
  }

  JoinExecuteResult execute(UUID requestId, String actor, JoinRequest request) {
    var key = new RequestKey(TenantContext.require(), actor, requestId);
    var cancelled = new AtomicBoolean();
    Runnable release = acquire();
    try {
      if (active.putIfAbsent(key, cancelled) != null) throw new Busy();
      try {
        var plan = planner.plan(request);
        var budget = JoinExecutionBudget.shared(REQUEST_WINDOW, plan.left().timeoutSeconds(),
            plan.right().timeoutSeconds(), JoinDescriber.METADATA_BYTES, cancelled);
        audit.started(facts(plan, 0, 0, 0));
        var evidence = describe(plan, budget);
        return executor.executeStarted(plan, evidence, budget);
      } finally {
        active.remove(key, cancelled);
      }
    } finally {
      release.run();
    }
  }

  boolean cancel(UUID requestId, String actor) {
    AtomicBoolean cancelled = active.get(new RequestKey(TenantContext.require(), actor, requestId));
    if (cancelled == null) return false;
    cancelled.set(true);
    return true;
  }

  private Runnable acquire() {
    try {
      return permits.acquire();
    } catch (IllegalStateException unavailable) {
      throw new Busy();
    }
  }

  private JoinDescribeResult describe(Plan plan, MultiTargetDescribeBudget budget) {
    try {
      return describer.describe(plan, budget);
    } catch (JoinDescribeFailure failure) {
      String action = switch (failure.state()) {
        case CANCELLED -> JoinAudit.ACTION_CANCELLED;
        case FAILED -> JoinAudit.ACTION_FAILED;
        case REJECTED -> JoinAudit.ACTION_REJECTED;
      };
      audit.terminal(action, facts(plan, failure.fieldsCalls(), failure.leaseAttempts(), failure.rowQueries()),
          failure.failedSideText(), failure.code());
      throw failure;
    }
  }

  private static Facts facts(Plan plan, int fields, int leases, int rowQueries) {
    return new Facts(plan.joinId(), plan.left().questionId(), plan.left().questionVersion(),
        plan.right().questionId(), plan.right().questionVersion(), fields, leases, 0, rowQueries,
        0, 0, 0, 0, List.of());
  }
}
