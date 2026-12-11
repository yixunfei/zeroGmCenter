package com.gmweb.queryexecution;

import com.gmweb.datasource.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class DatasetStreamFactory {
  private final DatasetQueryPlanner planner;
  private final DatasetResultMapper mapper;
  private final DataConnectionService connections;
  private final ExecutionPermits permits;

  public DatasetStreamFactory(
      DatasetQueryPlanner planner,
      DatasetResultMapper mapper,
      DataConnectionService connections,
      ExecutionPermits permits) {
    this.planner = planner;
    this.mapper = mapper;
    this.connections = connections;
    this.permits = permits;
  }

  public DatasetStream open(
      long dataset, PreviewRequest request, ExecutionStamp expected, Runnable guard) {
    return open(dataset, request, expected, guard, List.of());
  }

  public DatasetStream open(long dataset, PreviewRequest request, ExecutionStamp expected, Runnable guard,
      List<RelativeTime.Bounds> windows) {
    guard.run();
    var plan = windows.isEmpty() ? planner.prepare(dataset, request) : planner.prepareFrozen(dataset, request, windows);
    DatasetQueryPlanner.requireSame(expected, plan.summary().stamp());
    boolean http = "HTTP_JSON".equals(plan.summary().sourceType());
    // Fail closed: without a registered pagination protocol (any mode) an HTTP source keeps
    // single-response preview semantics and never masquerades as a complete continuous read.
    if (http && plan.physical().httpPagination() == null && plan.physical().httpOffsetPagination() == null
        && plan.physical().httpCursorPagination() == null)
      throw new IllegalArgumentException("此 API 只提供单次响应预览，尚未配置完整分页协议");
    var policy = new ExecutionPolicyGuard(planner, mapper, plan, request);
    Runnable release = permits.acquire();
    ConnectorSessions.Lease lease;
    try {
      lease = connections.lease(plan.binding().dataSourceId());
    } catch (RuntimeException failure) {
      release.run();
      throw failure;
    }
    DatasetStream stream;
    try {
      QueryCursor cursor;
      try {
        cursor = lease.session().openCursor(
            plan.physical(), http ? policy.pageGuard(guard, plan.summary().stamp().connectionId(), connections) : () -> {
              try {
                guard.run();
              } catch (RuntimeException refusal) {
                throw new DispatchGuardRefusal(refusal);
              }
            });
      } catch (DispatchGuardRefusal refusal) {
        throw refusal.original;
      } catch (PaginationBudgetFailure budget) {
        // a registered budget that trips during the eager first page stays recognizable
        throw budget;
      } catch (IllegalArgumentException invalid) {
        throw invalid;
      } catch (Exception failure) {
        throw SourceReadFailure.safe(failure);
      }
      stream = new DatasetStream(policy, lease, cursor, guard, release);
    } catch (RuntimeException failure) {
      try {
        lease.close();
      } finally {
        release.run();
      }
      throw failure;
    }
    try {
      stream.validate();
      return stream;
    } catch (RuntimeException failure) {
      stream.close();
      throw failure;
    }
  }

  private static final class DispatchGuardRefusal extends RuntimeException {
    private final RuntimeException original;

    private DispatchGuardRefusal(RuntimeException original) {
      super(original);
      this.original = original;
    }
  }
}
