package com.gmweb.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinDescribeResult.KeyEvidence;
import com.gmweb.routing.JoinDescribeResult.SideEvidence;
import com.gmweb.routing.JoinExecuteFailure.Facts;
import com.gmweb.routing.JoinExecuteFailure.SideFacts;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetReadResult.Continuation;
import com.gmweb.routing.MultiTargetReadResult.TargetReadState;
import com.gmweb.routing.MultiTargetReadResult.TargetReadSummary;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Shared fixtures of the H07-QUERY-DIAGNOSTICS-FACTORY D01 tests.
 *
 * <p>Every builder here <b>directly constructs the real fact records</b> ({@code MultiTargetReadResult},
 * {@code JoinExecuteFailure.Facts}, {@code SideEvidence} ...) in test code; nothing is a trace recorded from a
 * database, an executor run or a serialized JSON file. The builder named {@link #firstPageOrderedNone()} follows
 * the real first-page shape of design R10 §15.1 (rowQueries=1/1, rows=50/50, ordinal=0/1, NONE without dedupState)
 * as a projection reference; the §15.6 B/A/C builders are explicitly labelled fixtures of the accepted
 * fixed-point examples, used to assert the input-to-output mapping only - no H05 merge/page/budget loop is
 * re-run and no byte figure is re-measured against a database.</p>
 */
final class QueryDiagnosticsFactoryFixtures {

  /** The project default Jackson path: no global customization exists (S-1), so a plain mapper is faithful. */
  static final ObjectMapper MAPPER = new ObjectMapper();

  /** Unique marker that must never appear in any serialized diagnostics document. */
  static final String SENSITIVE_MARKER = "s3cr3t-phys-marker-7f29";
  static final String SENSITIVE_CAUSE = "cause-secret-pwd-9x41";

  private QueryDiagnosticsFactoryFixtures() {}

  static JsonNode toJson(Object value) {
    return MAPPER.valueToTree(value);
  }

  static String jsonString(Object value) {
    try {
      return MAPPER.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  static Set<String> fieldNames(JsonNode node) {
    Set<String> names = new LinkedHashSet<>();
    node.fieldNames().forEachRemaining(names::add);
    return names;
  }

  static TargetReadSummary target(int ordinal, TargetReadState state, int fieldsCalls, int rowQueries, int rows,
      boolean hasMore) {
    return new TargetReadSummary(ordinal, state, fieldsCalls, rowQueries, rows, hasMore);
  }

  /**
   * Base builder for multi-target read fixtures. Call facts other than the asserted ones are plausible stand-ins;
   * they are not projected and never asserted.
   */
  static MultiTargetReadResult multiPage(ReadMode mode, DedupMode dedup, int rawRows, int rawBytes, int outputRows,
      List<TargetReadSummary> targets, List<String> dedupKeys, Continuation continuation,
      boolean continuationSupported) {
    return new MultiTargetReadResult("plan-fixture", mode, dedup,
        continuation != null ? MultiTargetReadResult.PLAN_STATE_PREVIEW_PAGE
            : MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED,
        2, 1, 2, 2, 2, rawRows, rawBytes, outputRows, rawBytes / 2, List.of("ord", "no"), List.of(), true,
        MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW, false, continuationSupported, targets, dedupKeys,
        0L, 0L, 0L, 0L, continuation, outputRows);
  }

  /** Design R10 §15.1 real first-page shape: ORDERED+NONE, rowQueries=1/1, rows=50/50, ordinal=0/1. */
  static MultiTargetReadResult firstPageOrderedNone() {
    return multiPage(ReadMode.ORDERED, DedupMode.NONE, 100, 12000, 100,
        List.of(target(0, TargetReadState.READ, 1, 1, 50, false),
            target(1, TargetReadState.READ, 1, 1, 50, true)),
        List.of(), new Continuation("mt_1e9f-token", 1, 2), true);
  }

  /** §15.6 B1 fixture (directly constructed): EXPLICIT_KEY first page, raw=61/15024, targets rows (40,20). */
  static MultiTargetReadResult pageB1() {
    return multiPage(ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, 61, 15024, 50,
        List.of(target(0, TargetReadState.READ, 1, 1, 40, false),
            target(1, TargetReadState.READ, 1, 1, 20, true)),
        List.of("ord", "no"), new Continuation("mt_9a41-token", 1, 2), true);
  }

  /**
   * §15.6 B2 fixture: second page of the same token, raw=111/20624, targets rows (40,70). B2 target 1
   * hasMore=true matches the R10:1041 JSON and the trajectory table (p2 retains head=t1 key 101); the V01
   * item-3 premise ("JSON says false / design contradiction") was disproven by V02 — a premise error, not
   * a design erratum.
   */
  static MultiTargetReadResult pageB2() {
    return multiPage(ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, 111, 20624, 120,
        List.of(target(0, TargetReadState.READ, 1, 1, 40, false),
            target(1, TargetReadState.READ, 1, 1, 70, true)),
        List.of("ord", "no"), new Continuation("mt_9a41-token", 2, 3), true);
  }

  /** §15.6 B3 fixture: last page, raw=120/21632, targets rows (40,80), no next but dedupState stays. */
  static MultiTargetReadResult pageB3() {
    return multiPage(ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, 120, 21632, 130,
        List.of(target(0, TargetReadState.READ, 1, 1, 40, false),
            target(1, TargetReadState.READ, 1, 1, 80, false)),
        List.of("ord", "no"), null, true);
  }

  /**
   * §15.6 A1 fixture (R10:1078–1098): first page of the UNORDERED+NONE series (R10:987, R10:1088) — t0
   * partial (rows=50, hasMore=true), t1 NOT_RUN with the real 0 rowQueries; the NOT_RUN target keeps
   * fieldsCalls=1 (fields complete before reading, R10:1094). A1 is the first page and has next; A2 is the
   * last page. The series token is shared with A2 (R10:989, "mt_3f77..."), so it is pinned on A1's next.
   */
  static MultiTargetReadResult pageA1() {
    return multiPage(ReadMode.UNORDERED, DedupMode.NONE, 51, 12744, 50,
        List.of(target(0, TargetReadState.READ, 1, 1, 50, true),
            target(1, TargetReadState.NOT_RUN, 1, 0, 0, false)),
        List.of(), new Continuation("mt_3f77-token", 1, 2), true);
  }

  /**
   * §15.6 A2 fixture: last page of the UNORDERED+NONE series (R10:987, R10:1110; A1 is the first page and
   * has next) — rows (51,10) with t0 including the retained head consumed by this page (R10:1074,
   * R10:1113), raw=120/21632 (internal, NONE projects no dedupState), no next.
   */
  static MultiTargetReadResult pageA2() {
    return multiPage(ReadMode.UNORDERED, DedupMode.NONE, 120, 21632, 60,
        List.of(target(0, TargetReadState.READ, 1, 1, 51, false),
            target(1, TargetReadState.READ, 1, 1, 10, false)),
        List.of(), null, true);
  }

  /**
   * §15.6 C1 fixture (R10:1121–1135): one-shot ORDERED + EXPLICIT_KEY over the same logical dataset as the
   * B series — dedupState kept (keys=["ord","no"], rawRows=120, rawBytes=21632), targets keep the
   * source-faithful one-shot ORDERED rows=0/0 (both targets entered: rowQueries=1/1),
   * continuationSupported=false, no next.
   */
  static MultiTargetReadResult oneShotC1() {
    return multiPage(ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, 120, 21632, 0,
        List.of(target(0, TargetReadState.READ, 1, 1, 0, false),
            target(1, TargetReadState.READ, 1, 1, 0, false)),
        List.of("ord", "no"), null, false);
  }

  static Facts executeFacts(int fieldsCalls, int leaseAttempts, int dispatches, int rowQueries,
      List<SideFacts> sides) {
    return new Facts("join-fixture", 101L, 3L, 102L, 7L, fieldsCalls, leaseAttempts, dispatches, rowQueries,
        17L, 23L, 5L, 640L, sides);
  }

  static SideFacts sideFacts(Side side, int leaseAttempts, int dispatches, int rowQueries) {
    return new SideFacts(side, JoinExecuteFailure.SIDE_EXHAUSTED, leaseAttempts, dispatches, rowQueries, 41L);
  }

  static SideEvidence sideEvidence(Side side, int fieldsCalls, int leaseAttempts, int rowQueries) {
    return new SideEvidence(side, JoinDescribeResult.SIDE_DESCRIBED, fieldsCalls, leaseAttempts, rowQueries, 2,
        11L, Instant.parse("2026-09-20T10:15:30Z"),
        List.of(new KeyEvidence(0, "ord", SENSITIVE_MARKER, ValueType.INTEGER, ValueType.INTEGER, "INT UNSIGNED",
            false, true)),
        List.of(new Field(SENSITIVE_MARKER, ValueType.INTEGER, "INT UNSIGNED", false)));
  }
}
