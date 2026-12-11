package com.gmweb.routing;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.cache.DatasetPreviewCache;
import com.gmweb.service.FieldPolicyService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class DatasetQueryService {
  private final DatasetQueryPlanner planner;
  private final DataAccessService access;
  private final FieldPolicyService policies;
  private final DatasetFieldAccess fields;
  private final Optional<DatasetPreviewCache> previewCache;
  private final DatasetDrilldownReceipt drilldownReceipts;
  public DatasetQueryService(DatasetQueryPlanner planner, DataAccessService access, FieldPolicyService policies,
      DatasetFieldAccess fields, Optional<DatasetPreviewCache> previewCache, DatasetDrilldownReceipt drilldownReceipts) {
    this.planner = planner; this.access = access; this.policies = policies; this.fields = fields;
    this.previewCache = previewCache;
    this.drilldownReceipts = drilldownReceipts;
  }
  public ReadResult read(long datasetId, PreviewRequest request, String actor) {
    return read(datasetId, request, actor, false);
  }
  public ReadResult read(long datasetId, PreviewRequest request, String actor, boolean refresh) {
    return previewCache.flatMap(cache -> cache.readIfEligible(datasetId, request, actor, refresh))
        .orElseGet(() -> readPinned(datasetId, request, null, actor));
  }
  public ReadResult readPinned(long datasetId, PreviewRequest request, ExecutionStamp expected, String actor) {
    return readPinnedForDelivery(datasetId, request, expected, actor).result();
  }

  public record PinnedRead(ReadResult result, Map<String, FieldPolicyService.Decision> projection) {}

  /** Returns the actual VIEW decisions along with already-projected rows for a deferred delivery. */
  public PinnedRead readPinnedForDelivery(long datasetId, PreviewRequest request, ExecutionStamp expected, String actor) {
    Instant reference = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    var plan = planner.prepare(datasetId, request, reference);
    DatasetQueryPlanner.requireSame(expected, plan.summary().stamp());
    return readPrepared(datasetId, request, plan, reference, actor);
  }

  private PinnedRead readPrepared(long datasetId, PreviewRequest request, DatasetQueryPlanner.Prepared plan,
      Instant reference, String actor) {
    ReadResult result = access.read(plan.binding().dataSourceId(), plan.physical(), actor);
    Instant fetchedAt = Instant.now();
    // Re-resolve permissions and configuration after the external call, before releasing any rows.
    var current = planner.prepare(datasetId, request, reference);
    plan.requireSameRouteAndScope(current);
    var mapper = new DatasetResultMapper(policies, fields);
    var projection = mapper.projection(current, request);
    List<Map<String, Object>> rows = mapper.rows(current, request, result.rows(), projection);
    List<Field> columns = mapper.columns(current, request, projection);
    boolean approximateMetrics = "ELASTICSEARCH".equals(plan.summary().sourceType()) && request.aggregation() != null
        && request.aggregation().metrics().stream().anyMatch(metric -> !metric.operation().counts());
    boolean supportsDrilldown = DatasetDrilldown.supported(plan.summary(), request);
    String drilldownToken = supportsDrilldown && request.hasRelativeTime()
        ? drilldownReceipts.issue(reference, request, current, actor) : null;
    var response = new ReadResult(columns, rows, result.truncated(), result.completeness(), result.elapsedMs(),
        new ReadReceipt(fetchedAt, ReadOrigin.SOURCE, approximateMetrics, supportsDrilldown, drilldownToken));
    return new PinnedRead(response, projection);
  }

  public ReadResult drilldown(long dataset, PreviewRequest original, ExecutionStamp expected,
      Map<String, Object> group, String token, String actor) {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    var aggregate = planner.prepare(dataset, original, now);
    DatasetQueryPlanner.requireSame(expected, aggregate.summary().stamp());
    if (!DatasetDrilldown.supported(aggregate.summary(), original))
      throw new IllegalArgumentException("当前聚合来源无法衔接明细");
    Instant reference = original.hasRelativeTime() ? drilldownReceipts.verify(token, original, aggregate, actor) : now;
    PreviewRequest detail = DatasetDrilldown.detail(original, group, ConnectorType.valueOf(aggregate.summary().sourceType()),
        aggregate.dataset().fields());
    var target = planner.prepare(dataset, detail, reference);
    DatasetQueryPlanner.requireSame(routingStamp(aggregate.summary().stamp()), routingStamp(target.summary().stamp()));
    if (!aggregate.resolvedScope().equals(target.resolvedScope()))
      throw new IllegalStateException("物理范围已变更，请重新运行查询后查看明细");
    ReadResult result = readPrepared(dataset, detail, target, reference, actor).result();
    aggregate.requireSameRouteAndScope(planner.prepare(dataset, original, reference));
    return result;
  }

  private static ExecutionStamp routingStamp(ExecutionStamp stamp) {
    return new ExecutionStamp(stamp.datasetId(), stamp.routeId(), stamp.bindingId(), stamp.connectionId(), stamp.routingVersions());
  }
}
