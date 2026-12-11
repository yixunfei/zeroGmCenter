package com.gmweb.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.VerifiedCursorException;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetRejection.Code;
import com.gmweb.routing.RoutingContract.FieldMapping;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Shared read-phase helpers of the multi-target execution slice (H05-MULTI-TARGET-READ-ORDERED R1).
 *
 * <p>Only facts the plan and the frozen describe evidence already carry are exposed here: the frozen compile/result
 * field lists, the registered logical-to-physical mapping of one target, the serialized byte width of one row and
 * the stable plan-level rejection shape. No helper re-resolves a target, re-reads metadata or decides a delivery
 * order; the serial unordered path and the ORDERED merge share these helpers instead of copying them.</p>
 */
final class MultiTargetReadSupport {
  /**
   * The single JSON writer of the read phase: a locally built row of already-normalized values is serializable by
   * construction, and the failure branch below only keeps the rejection typed instead of leaking a Jackson exception.
   */
  private static final ObjectMapper JSON = new ObjectMapper();

  private MultiTargetReadSupport() {}

  /** The frozen describe evidence as compile metadata (all predicate columns) or as the expected result fields. */
  static List<Field> fields(TargetEvidence evidence, boolean resultOnly) {
    List<Field> fields = new ArrayList<>();
    for (ColumnEvidence column : evidence.columns())
      if (!resultOnly || column.resultReturned())
        fields.add(new Field(column.physicalName(), column.valueType(), column.nativeType(), column.nullable()));
    return List.copyOf(fields);
  }

  /** The frozen binding mapping already resolved by the planner; a read never re-resolves to pick a target. */
  static String physicalOf(TargetPlan target, String logical) {
    if (target.binding() == null || target.binding().mapping() == null) return null;
    for (FieldMapping mapping : target.binding().mapping())
      if (logical.equals(mapping.logical())) return mapping.physical();
    return null;
  }

  /** UTF-8 length of one serialized row; used for raw row bytes and for committed output row bytes alike. */
  static int bytes(Map<String, Object> row, Plan plan, int ordinal) {
    try {
      return JSON.writeValueAsBytes(row).length;
    } catch (JsonProcessingException failure) {
      throw mismatch(plan, ordinal);
    }
  }

  /** Reads only this open attempt's dispatch fact, including the latest marker on a guard refusal. */
  static boolean wasDispatched(Throwable failure) {
    if (failure instanceof VerifiedCursorException fact) return fact.rowQueryDispatched();
    Throwable[] markers = failure.getSuppressed();
    for (int index = markers.length - 1; index >= 0; index--)
      if (markers[index] instanceof VerifiedCursorException fact) return fact.rowQueryDispatched();
    return false;
  }

  /** A stable plan-level rejection of one target; the cause is kept for triage and never shown to the caller. */
  static MultiTargetRejection rejection(Code code, Plan plan, int ordinal, Throwable cause) {
    MultiTargetRejection rejection = MultiTargetRejection.of(code, plan.planId(), plan.targetCount(), ordinal);
    if (cause != null) rejection.initCause(cause);
    return rejection;
  }

  /** The shared contract rejection of one target. */
  static MultiTargetRejection mismatch(Plan plan, int ordinal) {
    return rejection(Code.CONTRACT_MISMATCH, plan, ordinal, null);
  }
}
