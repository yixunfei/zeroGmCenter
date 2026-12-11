package com.gmweb.questions;

import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable value snapshot of one saved dataset query (H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION R1, design R3 §1.2
 * step 1): the query definition, the frozen execution stamp and the identity of exactly one loaded row.
 *
 * <p>It is a value copy, not a view: no JPA entity, no {@link DatasetQuestion} and no mutable collection is
 * reachable from it, and every list or map it exposes is unmodifiable. The join plan applies its own
 * authoritative deep freeze of nested filter values (see {@code MultiTargetFilterValues}) when the plan is
 * built; this record only guarantees that a caller cannot reach back into the parsed row.</p>
 *
 * <p>{@code definition} and {@code stamp} originate from the same loaded row. For continuous reads, validated
 * runtime values may replace explicitly opened filter values from that row. Aggregation stays as saved.</p>
 */
public record SavedQuerySnapshot(long questionId, long version, long datasetId, long gameId,
    PreviewRequest definition, ExecutionStamp stamp) {

  public SavedQuerySnapshot {
    definition = frozen(definition);
    stamp = frozen(stamp);
  }

  /** Unmodifiable copies of the stored definition's own lists; nested values are frozen by the plan. */
  private static PreviewRequest frozen(PreviewRequest definition) {
    if (definition == null) return null;
    return new PreviewRequest(definition.context(), copy(definition.fields()), copy(definition.filters()),
        copy(definition.sort()), definition.limit(), definition.aggregation(), definition.filterGroup());
  }

  /** Unmodifiable version map; a missing or partial map stays missing so the consumer can refuse it. */
  private static ExecutionStamp frozen(ExecutionStamp stamp) {
    if (stamp == null) return null;
    Map<String, Long> versions = stamp.versions() == null ? null
        : Collections.unmodifiableMap(new LinkedHashMap<>(stamp.versions()));
    return new ExecutionStamp(stamp.datasetId(), stamp.routeId(), stamp.bindingId(), stamp.connectionId(), versions);
  }

  /** Tolerates null elements: a malformed list must be rejected by the contract, not by an NPE. */
  private static <T> List<T> copy(List<T> values) {
    return values == null ? null : Collections.unmodifiableList(new ArrayList<>(values));
  }
}
