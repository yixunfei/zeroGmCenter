package com.gmweb.routing;

import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.fieldNames;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.firstPageOrderedNone;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.jsonString;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.multiPage;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.oneShotC1;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.pageA1;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.pageA2;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.pageB1;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.pageB2;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.pageB3;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.target;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.toJson;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetReadResult.TargetReadState;
import com.gmweb.routing.QueryDiagnosticsFactory.QueryDiagnostics;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Multi-target projections of H07-QUERY-DIAGNOSTICS-FACTORY D01: the §15.1 real first-page shape, the §15.6 B/A/C
 * fixture forms, vocabulary omissions and the closed 15-code rejection chain. Only the input-to-output mapping is
 * asserted; no H05 merge, page or budget loop is re-run.
 */
class QueryDiagnosticsFactoryMultiTargetTest {

  @Test
  void firstPageOrderedNoneMatchesDesign151Shape() {
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(firstPageOrderedNone()));

    assertThat(json.get("targetCount").asInt()).isEqualTo(2);
    assertThat(json.get("continuationSupported").asBoolean()).isTrue();
    assertThat(json.get("completeness").asText()).isEqualTo("BOUNDED_PREVIEW");
    assertThat(json.get("exportable").asBoolean()).isFalse();
    assertThat(json.get("mode").asText()).isEqualTo("ORDERED");
    assertThat(json.get("dedup").asText()).isEqualTo("NONE");
    assertThat(json.has("dedupState")).isFalse();
    assertThat(json.has("failure")).isFalse();
    assertThat(json.has("planId")).isFalse();

    JsonNode next = json.get("next");
    assertThat(fieldNames(next)).containsExactlyInAnyOrder("pageToken", "page", "nextPage");
    assertThat(next.get("pageToken").asText()).isEqualTo("mt_1e9f-token");
    assertThat(next.get("page").asInt()).isEqualTo(1);
    assertThat(next.get("nextPage").asInt()).isEqualTo(2);

    assertThat(json.get("targets")).hasSize(2);
    assertFullTarget(json.get("targets").get(0), 0, "READ", 1, 1, 50L, false);
    assertFullTarget(json.get("targets").get(1), 1, "READ", 1, 1, 50L, true);
  }

  @Test
  void b1FirstPageExplicitKeyCarriesDedupStateAndNext() {
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(pageB1()));
    assertThat(json.get("mode").asText()).isEqualTo("ORDERED");
    assertThat(json.get("dedup").asText()).isEqualTo("EXPLICIT_KEY");

    JsonNode dedupState = json.get("dedupState");
    assertThat(fieldNames(dedupState)).containsExactlyInAnyOrder("keys", "rawRows", "rawBytes");
    assertThat(jsonString(dedupState.get("keys"))).isEqualTo("[\"ord\",\"no\"]");
    assertThat(dedupState.get("rawRows").asLong()).isEqualTo(61L);
    assertThat(dedupState.get("rawBytes").asLong()).isEqualTo(15024L);

    JsonNode next = json.get("next");
    assertThat(next.get("pageToken").asText()).isEqualTo("mt_9a41-token");
    assertThat(next.get("page").asInt()).isEqualTo(1);
    assertThat(next.get("nextPage").asInt()).isEqualTo(2);

    assertFullTarget(json.get("targets").get(0), 0, "READ", 1, 1, 40L, false);
    assertFullTarget(json.get("targets").get(1), 1, "READ", 1, 1, 20L, true);
  }

  @Test
  void b2SecondPageKeepsSameTokenAndCumulativeRaw() {
    // B2 target 1 hasMore=true matches the R10:1041 JSON and the trajectory table (p2 retains head=t1 key
    // 101); the V01 item-3 premise ("JSON says false / design contradiction") was disproven by V02 — a
    // premise error, not a design erratum.
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(pageB2()));
    JsonNode dedupState = json.get("dedupState");
    assertThat(dedupState.get("rawRows").asLong()).isEqualTo(111L);
    assertThat(dedupState.get("rawBytes").asLong()).isEqualTo(20624L);

    JsonNode next = json.get("next");
    assertThat(next.get("pageToken").asText()).isEqualTo("mt_9a41-token");
    assertThat(next.get("page").asInt()).isEqualTo(2);
    assertThat(next.get("nextPage").asInt()).isEqualTo(3);

    assertFullTarget(json.get("targets").get(0), 0, "READ", 1, 1, 40L, false);
    assertFullTarget(json.get("targets").get(1), 1, "READ", 1, 1, 70L, true);
  }

  @Test
  void b3LastPageOmitsNextButKeepsDedupState() {
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(pageB3()));
    assertThat(json.has("next")).isFalse();

    JsonNode dedupState = json.get("dedupState");
    assertThat(dedupState.get("rawRows").asLong()).isEqualTo(120L);
    assertThat(dedupState.get("rawBytes").asLong()).isEqualTo(21632L);
    assertThat(jsonString(dedupState.get("keys"))).isEqualTo("[\"ord\",\"no\"]");

    assertFullTarget(json.get("targets").get(0), 0, "READ", 1, 1, 40L, false);
    assertFullTarget(json.get("targets").get(1), 1, "READ", 1, 1, 80L, false);
  }

  @Test
  void a1PartialFirstPageKeepsNotRunTargetRealZeros() {
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(pageA1()));
    assertThat(json.get("mode").asText()).isEqualTo("UNORDERED");
    assertFullTarget(json.get("targets").get(0), 0, "READ", 1, 1, 50L, true);
    // Real zeros of the NOT_RUN target are rows/rowQueries/hasMore only; fieldsCalls=1 is the pre-read
    // describe evidence (R10:1094, §4.6).
    assertFullTarget(json.get("targets").get(1), 1, "NOT_RUN", 1, 0, 0L, false);
    // A1 is the first page and has next; A2 is the last page and omits next, so the shared series token
    // (R10:989, "mt_3f77...") is pinned here on A1's next.
    assertThat(json.get("next").get("pageToken").asText()).isEqualTo("mt_3f77-token");
    assertThat(json.get("next").get("page").asInt()).isEqualTo(1);
    assertThat(json.has("dedupState")).isFalse();
  }

  @Test
  void a2LastPageOmitsNextAndDedupState() {
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(pageA2()));
    assertThat(json.get("mode").asText()).isEqualTo("UNORDERED");
    assertThat(json.has("next")).isFalse();
    assertThat(json.has("dedupState")).isFalse();
    // t0 rows=51 includes the retained head consumed by this page (R10:1074, R10:1113).
    assertFullTarget(json.get("targets").get(0), 0, "READ", 1, 1, 51L, false);
    assertFullTarget(json.get("targets").get(1), 1, "READ", 1, 1, 10L, false);
  }

  @Test
  void c1OneShotOrderedKeepsRealZeroRows() {
    // R10:1121–1135: C1 is the one-shot ORDERED + EXPLICIT_KEY form — dedupState kept with the B-series
    // converged raw figures, one-shot ORDERED target rows stay the source-faithful 0/0 (targets entered,
    // rowQueries=1/1), continuationSupported=false, no next.
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(oneShotC1()));
    assertThat(json.get("continuationSupported").asBoolean()).isFalse();
    assertThat(json.get("mode").asText()).isEqualTo("ORDERED");
    assertThat(json.get("dedup").asText()).isEqualTo("EXPLICIT_KEY");

    JsonNode dedupState = json.get("dedupState");
    assertThat(fieldNames(dedupState)).containsExactlyInAnyOrder("keys", "rawRows", "rawBytes");
    assertThat(jsonString(dedupState.get("keys"))).isEqualTo("[\"ord\",\"no\"]");
    assertThat(dedupState.get("rawRows").asLong()).isEqualTo(120L);
    assertThat(dedupState.get("rawBytes").asLong()).isEqualTo(21632L);

    assertThat(json.has("next")).isFalse();
    assertFullTarget(json.get("targets").get(0), 0, "READ", 1, 1, 0L, false);
    assertFullTarget(json.get("targets").get(1), 1, "READ", 1, 1, 0L, false);
  }

  @Test
  void nullModeAndDedupAreOmitted() {
    com.gmweb.routing.MultiTargetReadResult result = multiPage(null, null, 10, 100, 10,
        List.of(target(0, TargetReadState.READ, 1, 1, 10, false)), List.of(), null, false);
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(result));
    assertThat(json.has("mode")).isFalse();
    assertThat(json.has("dedup")).isFalse();
    assertThat(json.get("targetCount").asInt()).isEqualTo(1);
  }

  @Test
  void foreignCompletenessIsOmittedAndNeverUpgraded() {
    // A drained batch is not rewritten to COMPLETE (design §4.8); a foreign source value is hidden field-level.
    com.gmweb.routing.MultiTargetReadResult result = new com.gmweb.routing.MultiTargetReadResult(
        "plan-x", ReadMode.UNORDERED, DedupMode.NONE,
        com.gmweb.routing.MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED,
        2, 0, 2, 2, 2, 80, 4000, 80, 2000, List.of("ord"), List.of(), false, "COMPLETE", false, false,
        List.of(target(0, TargetReadState.READ, 1, 1, 80, false)));
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(result));
    assertThat(json.has("completeness")).isFalse();
    assertThat(json.get("targets").get(0).get("rows").asLong()).isEqualTo(80L);
  }

  @Test
  void explicitKeyWithEmptyKeysOmitsDedupState() {
    com.gmweb.routing.MultiTargetReadResult result = multiPage(ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, 9, 900, 9,
        List.of(target(0, TargetReadState.READ, 1, 1, 9, false)), List.of(), null, false);
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(result));
    assertThat(json.get("dedup").asText()).isEqualTo("EXPLICIT_KEY");
    assertThat(json.has("dedupState")).isFalse();
  }

  @Test
  void noneModeWithRawCountersStillOmitsDedupState() {
    // NONE hides the whole section without assuming raw == 0 (design §4.6).
    com.gmweb.routing.MultiTargetReadResult result = multiPage(ReadMode.UNORDERED, DedupMode.NONE, 42, 4200, 42,
        List.of(target(0, TargetReadState.READ, 1, 1, 42, false)), List.of(), null, false);
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRead(result));
    assertThat(json.get("dedup").asText()).isEqualTo("NONE");
    assertThat(json.has("dedupState")).isFalse();
  }

  @Test
  void nullTargetStateOmitsOnlyThatField() {
    com.gmweb.routing.MultiTargetReadResult result = multiPage(ReadMode.UNORDERED, DedupMode.NONE, 5, 500, 5,
        List.of(target(0, null, 1, 1, 5, false)), List.of(), null, false);
    JsonNode entry = toJson(QueryDiagnosticsFactory.forMultiTargetRead(result)).get("targets").get(0);
    assertThat(entry.has("state")).isFalse();
    assertThat(entry.get("ordinal").asInt()).isEqualTo(0);
    assertThat(entry.get("rows").asLong()).isEqualTo(5L);
  }

  @Test
  void rejectionEveryCodeProjectsLiteralAndFixedMessage() {
    for (MultiTargetRejection.Code code : MultiTargetRejection.Code.values()) {
      QueryDiagnostics diagnostics = QueryDiagnosticsFactory.forMultiTargetRejection(
          MultiTargetRejection.of(code, "plan-x", 3, 1));
      JsonNode json = toJson(diagnostics);
      assertThat(json.get("targetCount").asInt()).isEqualTo(3);

      JsonNode failure = json.get("failure");
      assertThat(fieldNames(failure)).containsExactlyInAnyOrder(
          "code", "message", "planId", "ordinal", "failedTargetOrdinal", "failedTargetCount");
      assertThat(failure.get("code").asText()).isEqualTo(code.code());
      assertThat(failure.get("message").asText()).isEqualTo(code.message());
      assertThat(failure.get("planId").asText()).isEqualTo("plan-x");
      assertThat(failure.get("ordinal").asInt()).isEqualTo(1);
      assertThat(failure.get("failedTargetOrdinal").asInt()).isEqualTo(1);
      assertThat(failure.get("failedTargetCount").asInt()).isEqualTo(3);
    }
  }

  @Test
  void rejectionKeepsRealZeroOrdinalAndOmitsSentinel() {
    JsonNode realZero = toJson(QueryDiagnosticsFactory.forMultiTargetRejection(
        MultiTargetRejection.of(MultiTargetRejection.Code.STABLE_KEY_NOT_UNIQUE, "plan-z", 2, 0)))
        .get("failure");
    assertThat(realZero.get("ordinal").asInt()).isEqualTo(0);
    assertThat(realZero.get("failedTargetOrdinal").asInt()).isEqualTo(0);

    JsonNode sentinel = toJson(QueryDiagnosticsFactory.forMultiTargetRejection(
        MultiTargetRejection.of(MultiTargetRejection.Code.REQUEST_INVALID, "plan-z", 2,
            MultiTargetRejection.NO_TARGET_ORDINAL)))
        .get("failure");
    assertThat(sentinel.has("ordinal")).isFalse();
    assertThat(sentinel.has("failedTargetOrdinal")).isFalse();
  }

  @Test
  void rejectionTargetCountZeroMatchesDesign154() {
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRejection(
        MultiTargetRejection.of(MultiTargetRejection.Code.REQUEST_INVALID, "", 0,
            MultiTargetRejection.NO_TARGET_ORDINAL)));
    assertThat(fieldNames(json)).containsExactlyInAnyOrder("schemaVersion", "scope", "targetCount", "failure");
    assertThat(json.get("targetCount").asInt()).isEqualTo(0);

    JsonNode failure = json.get("failure");
    assertThat(fieldNames(failure)).containsExactlyInAnyOrder("code", "message", "failedTargetCount");
    assertThat(failure.get("code").asText()).isEqualTo("MULTI_TARGET_REQUEST_INVALID");
    assertThat(failure.get("message").asText())
        .isEqualTo(MultiTargetRejection.Code.REQUEST_INVALID.message());
    assertThat(failure.get("failedTargetCount").asInt()).isEqualTo(0);
  }

  @Test
  void rejectionEmptyOrNullPlanIdIsOmitted() {
    JsonNode empty = toJson(QueryDiagnosticsFactory.forMultiTargetRejection(
        MultiTargetRejection.of(MultiTargetRejection.Code.NOT_FOUND, "", 2, 1))).get("failure");
    assertThat(empty.has("planId")).isFalse();

    JsonNode missing = toJson(QueryDiagnosticsFactory.forMultiTargetRejection(
        MultiTargetRejection.of(MultiTargetRejection.Code.NOT_FOUND, null, 2, 1))).get("failure");
    assertThat(missing.has("planId")).isFalse();
  }

  @Test
  void rejectionForeignCodeOmitsWholeFailure() {
    MultiTargetRejection foreign = new MultiTargetRejection(MultiTargetRejection.Code.FORBIDDEN, "plan-x", 2, 1) {
      @Override public String code() {
        return "JOIN_TIMEOUT";
      }
    };
    JsonNode json = toJson(QueryDiagnosticsFactory.forMultiTargetRejection(foreign));
    assertThat(json.has("failure")).isFalse();
    assertThat(json.get("targetCount").asInt()).isEqualTo(2);
    assertThat(fieldNames(json)).containsExactlyInAnyOrder("schemaVersion", "scope", "targetCount");
  }

  @Test
  void singleTargetEntryStaysReducedWhileMultiTargetEntryIsFull() {
    JsonNode single = toJson(QueryDiagnosticsFactory.forSingleTarget(
        new com.gmweb.datasource.DataContract.ReadResult(
            List.of(), List.of(java.util.Map.of("a", 1)), true, "PREVIEW_LIMIT", 5L)));
    assertThat(fieldNames(single.get("targets").get(0))).containsExactlyInAnyOrder("rows", "hasMore");

    JsonNode multi = toJson(QueryDiagnosticsFactory.forMultiTargetRead(firstPageOrderedNone()));
    assertThat(fieldNames(multi.get("targets").get(0))).containsExactlyInAnyOrder(
        "ordinal", "state", "fieldsCalls", "rowQueries", "rows", "hasMore", "callFacts");
  }


  /** A multi-target full entry carries exactly the six scalars plus callFacts with its two counters. */
  private static void assertFullTarget(JsonNode entry, int ordinal, String state, int fieldsCalls, int rowQueries,
      long rows, boolean hasMore) {
    assertThat(fieldNames(entry)).containsExactlyInAnyOrder(
        "ordinal", "state", "fieldsCalls", "rowQueries", "rows", "hasMore", "callFacts");
    assertThat(entry.get("ordinal").asInt()).isEqualTo(ordinal);
    assertThat(entry.get("state").asText()).isEqualTo(state);
    assertThat(entry.get("fieldsCalls").asInt()).isEqualTo(fieldsCalls);
    assertThat(entry.get("rowQueries").asInt()).isEqualTo(rowQueries);
    assertThat(entry.get("rows").asLong()).isEqualTo(rows);
    assertThat(entry.get("hasMore").asBoolean()).isEqualTo(hasMore);
    JsonNode callFacts = entry.get("callFacts");
    assertThat(fieldNames(callFacts)).containsExactlyInAnyOrder("fields", "rowQueries");
    assertThat(callFacts.get("fields").asInt()).isEqualTo(fieldsCalls);
    assertThat(callFacts.get("rowQueries").asInt()).isEqualTo(rowQueries);
  }
}
