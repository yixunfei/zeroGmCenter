package com.gmweb.routing;

import com.gmweb.datasource.DataContract.ValueType;
import java.time.Instant;
import java.util.List;

/**
 * Describe-time evidence of one accepted unordered plan (design §1.2 / §1.4).
 *
 * <p>Column evidence records what {@code fields()} returned when it was called. It is not a claim that a later row
 * query's {@code ResultSetMetaData} was checked. Opening and reading states are named only as the handover contract;
 * this slice never opens a cursor.</p>
 */
public record MultiTargetDescribeResult(
    String planId,
    MultiTargetContract.ReadMode mode,
    MultiTargetContract.DedupMode dedup,
    PlanState planState,
    int fieldsCalls,
    int rawBytes,
    List<TargetEvidence> targets,
    List<String> logicalOutput) {

  public MultiTargetDescribeResult {
    targets = List.copyOf(targets);
    logicalOutput = List.copyOf(logicalOutput);
  }

  /** Plan states this slice can actually reach, plus the later states it only hands over. */
  public enum PlanState {
    DESCRIBED,
    /** Handover only: opening a verified cursor is not implemented by describe. */
    OPENING,
    /** Handover only: reading rows is not implemented by describe. */
    READING
  }

  /** Per-target outcome. {@code NOT_RUN} means describe never called {@code fields} for that ordinal. */
  public enum TargetState { DESCRIBED, NOT_RUN, FAILED, CANCELLED }

  /**
   * One physical column taken from the describe evidence. {@code resultReturned} is true only when the column is
   * part of the actual SELECT output.
   */
  public record ColumnEvidence(int targetOrdinal, String logicalName, String physicalName, ValueType valueType,
      String nativeType, boolean nullable, boolean resultReturned, Instant describedAt, long connectionVersion) {}

  /**
   * One target after describe, including the call fact even when the call failed. {@code uniqueKeyColumns} is the
   * physical column set of the uniqueness constraint that admitted the ORDERED stable key of this target; it stays
   * empty for an unordered describe and for a target that never reached the uniqueness evidence.
   */
  public record TargetEvidence(int ordinal, TargetState state, int fieldsCalls, int rowQueries,
      List<ColumnEvidence> columns, List<String> compileFields, List<String> expectedResultFields,
      List<String> uniqueKeyColumns) {
    public TargetEvidence {
      columns = List.copyOf(columns);
      compileFields = List.copyOf(compileFields);
      expectedResultFields = List.copyOf(expectedResultFields);
      uniqueKeyColumns = List.copyOf(uniqueKeyColumns);
    }

    /** Accepted UNORDERED describe shape: no uniqueness evidence exists for this slice. */
    public TargetEvidence(int ordinal, TargetState state, int fieldsCalls, int rowQueries,
        List<ColumnEvidence> columns, List<String> compileFields, List<String> expectedResultFields) {
      this(ordinal, state, fieldsCalls, rowQueries, columns, compileFields, expectedResultFields, List.of());
    }
  }

  /** Caller-visible projection: schema facts per logical column, never a physical column or object name. */
  public record Summary(String planId, MultiTargetContract.ReadMode mode, MultiTargetContract.DedupMode dedup,
      PlanState planState, int fieldsCalls, int rawBytes, List<TargetSummary> targets, List<String> logicalOutput) {
    public Summary {
      targets = List.copyOf(targets);
      logicalOutput = List.copyOf(logicalOutput);
    }
  }

  /** One target as summarised for a caller: outcome and call facts without compile/result column lists. */
  public record TargetSummary(int ordinal, TargetState state, int fieldsCalls, int rowQueries,
      List<ColumnSummary> columns) {
    public TargetSummary {
      columns = List.copyOf(columns);
    }
  }

  /** One logical output column as summarised for a caller; a predicate-only enforced column has a null name. */
  public record ColumnSummary(String logicalName, ValueType valueType, String nativeType, boolean nullable,
      boolean resultReturned, Instant describedAt, long connectionVersion) {}

  /** Restricted projection of a describe result; the source of truth remains the full record. */
  public static Summary summaryOf(MultiTargetDescribeResult result) {
    return new Summary(result.planId(), result.mode(), result.dedup(), result.planState(), result.fieldsCalls(),
        result.rawBytes(), result.targets().stream().map(target -> new TargetSummary(target.ordinal(), target.state(),
            target.fieldsCalls(), target.rowQueries(), target.columns().stream().map(column -> new ColumnSummary(
                column.logicalName(), column.valueType(), column.nativeType(), column.nullable(),
                column.resultReturned(), column.describedAt(), column.connectionVersion())).toList())).toList(),
        result.logicalOutput());
  }
}
