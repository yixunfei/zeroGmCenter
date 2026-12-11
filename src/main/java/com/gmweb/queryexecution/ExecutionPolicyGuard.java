package com.gmweb.queryexecution;

import com.gmweb.datasource.DataConnectionService;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetResultMapper;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.cache.PreviewCachePolicySnapshot.FieldDecisionPair;
import java.util.List;
import java.util.Map;

/**
 * Reusable execution-policy review for one prepared read: the caller authorization guard, a live
 * re-plan compared against the captured execution stamp and resolved scope, and the field-policy
 * decisions used to project the results.
 *
 * <p>{@link DatasetStream#validate()} runs the plain review at every batch boundary; HTTP
 * pagination wraps the same review as a per-page guard (plus a live connection-enabled check) so
 * every page request — including the lookahead inside a full batch — is preceded by the complete
 * policy review, not only by authorization and connection state.
 */
final class ExecutionPolicyGuard {
  private final DatasetQueryPlanner planner;
  private final DatasetResultMapper mapper;
  private final DatasetQueryPlanner.Prepared plan;
  private final PreviewRequest request;
  private final Map<String, FieldDecisionPair> policySnapshot;

  ExecutionPolicyGuard(
      DatasetQueryPlanner planner,
      DatasetResultMapper mapper,
      DatasetQueryPlanner.Prepared plan,
      PreviewRequest request) {
    this.planner = planner;
    this.mapper = mapper;
    this.plan = plan;
    this.request = request;
    this.policySnapshot = mapper.policySnapshot(plan);
  }

  DatasetResultMapper.ProjectedBatch project(List<Map<String, Object>> rows) {
    return mapper.projectBatch(plan, request, rows, policySnapshot);
  }

  /** Authorization guard, live plan comparison and field-policy decision comparison. */
  void validate(Runnable guard) {
    guard.run();
    plan.requireSameRouteAndScope(planner.prepare(plan.dataset().id(), request));
    if (!policySnapshot.equals(mapper.policySnapshot(plan)))
      throw new IllegalStateException("字段权限或脱敏规则已变化，请重新运行");
  }

  /**
   * Per-page guard for HTTP pagination: the full policy review plus a live check that the
   * connection still exists and stays enabled, executed before every page request leaves.
   */
  Runnable pageGuard(Runnable guard, long connectionId, DataConnectionService connections) {
    return () -> {
      validate(guard);
      connections.requireEnabled(connectionId);
    };
  }
}
