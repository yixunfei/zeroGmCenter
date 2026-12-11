package com.gmweb.routing;

import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.SENSITIVE_CAUSE;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.SENSITIVE_MARKER;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.executeFacts;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.fieldNames;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.firstPageOrderedNone;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.jsonString;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.sideEvidence;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.sideFacts;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.toJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinPlan.OutputColumn;
import com.gmweb.routing.QueryDiagnosticsFactory.QueryDiagnostics;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Core acceptance of H07-QUERY-DIAGNOSTICS-FACTORY D01: the seven entries, the single-target and join-success
 * projections, immutability and the message/cause leak guards. Fact records are constructed directly in the
 * fixtures (see {@link QueryDiagnosticsFactoryFixtures}); serialization uses the project default Jackson path.
 */
class QueryDiagnosticsFactoryTest {

  @Test
  void sevenEntriesCarrySchemaVersionScopeAndSuccessFailureMutex() {
    QueryDiagnostics single = QueryDiagnosticsFactory.forSingleTarget(
        new ReadResult(List.of(), List.of(Map.of("a", 1)), true, "PREVIEW_LIMIT", 5L));
    QueryDiagnostics multiRead = QueryDiagnosticsFactory.forMultiTargetRead(firstPageOrderedNone());
    QueryDiagnostics multiRejection = QueryDiagnosticsFactory.forMultiTargetRejection(
        MultiTargetRejection.of(MultiTargetRejection.Code.FORBIDDEN, "plan-1", 2, 1));
    QueryDiagnostics joinExecute = QueryDiagnosticsFactory.forJoinExecute(joinExecuteResult("COMPLETE"));
    QueryDiagnostics joinExecuteFailure = QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
        JoinExecuteFailure.Code.TIMEOUT, "join-1", null, JoinExecuteFailure.STAGE_EXECUTE,
        executeFacts(1, 2, 2, 2, List.of(sideFacts(Side.LEFT, 1, 1, 1), sideFacts(Side.RIGHT, 1, 1, 1))), null));
    QueryDiagnostics joinDescribeFailure = QueryDiagnosticsFactory.forJoinDescribeFailure(
        JoinDescribeFailure.of(JoinDescribeFailure.Code.SOURCE_FAILED, "join-1", Side.LEFT, 1, 1, 0, 512,
            List.of(sideEvidence(Side.LEFT, 1, 1, 0)), null));
    QueryDiagnostics joinPlanRejection = QueryDiagnosticsFactory.forJoinPlanRejection(
        JoinRejection.of(JoinRejection.Code.FORBIDDEN, "join-1", Side.LEFT));

    List<QueryDiagnostics> all = List.of(single, multiRead, multiRejection, joinExecute, joinExecuteFailure,
        joinDescribeFailure, joinPlanRejection);
    for (QueryDiagnostics diagnostics : all) {
      assertThat(diagnostics.schemaVersion()).isEqualTo("query-diagnostics/1");
      assertThat(diagnostics.scope()).isEqualTo("REQUEST");
      JsonNode json = toJson(diagnostics);
      assertThat(json.get("schemaVersion").asText()).isEqualTo("query-diagnostics/1");
      assertThat(json.get("scope").asText()).isEqualTo("REQUEST");
      // Success domain and failure are mutually exclusive (design §2.1).
      assertThat(json.has("failure")).isNotEqualTo(
          json.has("targets") || json.has("completeness") || json.has("mode"));
    }
    assertThat(single.failure()).isNull();
    assertThat(multiRead.failure()).isNull();
    assertThat(joinExecute.failure()).isNull();
    assertThat(multiRejection.failure()).isNotNull();
    assertThat(multiRejection.targets()).isNull();
    assertThat(joinExecuteFailure.failure()).isNotNull();
    assertThat(joinDescribeFailure.failure()).isNotNull();
    assertThat(joinPlanRejection.failure()).isNotNull();
    assertThat(single.targetCount()).isEqualTo(1);
    assertThat(multiRejection.targetCount()).isEqualTo(2);
    assertThat(joinExecute.targetCount()).isEqualTo(2);
  }

  @Test
  void singleTargetProjectsOnlyReducedEntry() {
    ReadResult result = new ReadResult(List.of(),
        List.of(Map.of("credit_card", SENSITIVE_MARKER), Map.of("ok", 2)), true, "PREVIEW_LIMIT", 5L);
    JsonNode json = toJson(QueryDiagnosticsFactory.forSingleTarget(result));

    assertThat(json.get("targetCount").asInt()).isEqualTo(1);
    assertThat(json.get("continuationSupported").asBoolean()).isFalse();
    assertThat(json.get("completeness").asText()).isEqualTo("PREVIEW_LIMIT");
    assertThat(json.get("exportable").asBoolean()).isFalse();
    assertThat(json.has("mode")).isFalse();
    assertThat(json.has("dedup")).isFalse();
    assertThat(json.has("dedupState")).isFalse();
    assertThat(json.has("next")).isFalse();
    assertThat(json.has("failure")).isFalse();

    JsonNode entry = json.get("targets").get(0);
    assertThat(fieldNames(entry)).containsExactlyInAnyOrder("rows", "hasMore");
    assertThat(entry.get("rows").asLong()).isEqualTo(2L);
    assertThat(entry.get("hasMore").asBoolean()).isTrue();
    assertThat(jsonString(QueryDiagnosticsFactory.forSingleTarget(result))).doesNotContain(SENSITIVE_MARKER);
  }

  @Test
  void singleTargetCompletenessWhitelist() {
    ReadResult complete = new ReadResult(List.of(), List.of(), false, "COMPLETE", 1L);
    assertThat(toJson(QueryDiagnosticsFactory.forSingleTarget(complete)).get("completeness").asText())
        .isEqualTo("COMPLETE");

    ReadResult foreign = new ReadResult(List.of(), List.of(), false, "EXPORT_GRADE", 1L);
    assertThat(toJson(QueryDiagnosticsFactory.forSingleTarget(foreign)).has("completeness")).isFalse();

    ReadResult missing = new ReadResult(List.of(), List.of(), false, null, 1L);
    assertThat(toJson(QueryDiagnosticsFactory.forSingleTarget(missing)).has("completeness")).isFalse();
  }

  @Test
  void joinExecuteSuccessProjectsOnlyWhitelist() {
    JsonNode json = toJson(QueryDiagnosticsFactory.forJoinExecute(joinExecuteResult("COMPLETE")));
    assertThat(fieldNames(json)).containsExactlyInAnyOrder(
        "schemaVersion", "scope", "targetCount", "completeness", "exportable");
    assertThat(json.get("targetCount").asInt()).isEqualTo(2);
    assertThat(json.get("completeness").asText()).isEqualTo("COMPLETE");
    assertThat(json.get("exportable").asBoolean()).isFalse();

    String raw = jsonString(QueryDiagnosticsFactory.forJoinExecute(joinExecuteResult("COMPLETE")));
    assertThat(raw).doesNotContain("scannedBuildRows").doesNotContain("scannedProbeRows")
        .doesNotContain("outputRows").doesNotContain(SENSITIVE_MARKER);
  }

  @Test
  void joinExecuteForeignCompletenessIsOmitted() {
    JsonNode json = toJson(QueryDiagnosticsFactory.forJoinExecute(joinExecuteResult("ALMOST_DONE")));
    assertThat(json.has("completeness")).isFalse();
    assertThat(json.get("targetCount").asInt()).isEqualTo(2);
  }

  @Test
  void constructedDiagnosticsAreImmutableAndInputMutationSafe() {
    List<com.gmweb.routing.MultiTargetReadResult.TargetReadSummary> mutableTargets = new ArrayList<>(
        firstPageOrderedNone().targets());
    com.gmweb.routing.MultiTargetReadResult result = QueryDiagnosticsFactoryFixtures.multiPage(
        com.gmweb.routing.MultiTargetContract.ReadMode.ORDERED,
        com.gmweb.routing.MultiTargetContract.DedupMode.EXPLICIT_KEY, 61, 15024, 50, mutableTargets,
        new ArrayList<>(List.of("ord", "no")),
        new com.gmweb.routing.MultiTargetReadResult.Continuation("mt_im-token", 1, 2), true);

    QueryDiagnostics diagnostics = QueryDiagnosticsFactory.forMultiTargetRead(result);
    String before = jsonString(diagnostics);
    mutableTargets.clear();

    assertThat(diagnostics.targets()).hasSize(2);
    assertThat(jsonString(diagnostics)).isEqualTo(before);
    assertThatThrownBy(() -> diagnostics.targets().add(null)).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> diagnostics.dedupState().keys().add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(diagnostics.targets().get(0).ordinal()).isEqualTo(0);
  }

  @Test
  void failureMessageIsFixedEnumTextNotOverriddenGetMessage() {
    JoinRejection hacked = new JoinRejection(JoinRejection.Code.FORBIDDEN, "join-x", Side.LEFT) {
      @Override public String getMessage() {
        return "HACKED " + SENSITIVE_CAUSE;
      }
    };
    QueryDiagnostics diagnostics = QueryDiagnosticsFactory.forJoinPlanRejection(hacked);
    assertThat(diagnostics.failure().message()).isEqualTo(JoinRejection.Code.FORBIDDEN.message());
    String raw = jsonString(diagnostics);
    assertThat(raw).contains(JoinRejection.Code.FORBIDDEN.message());
    assertThat(raw).doesNotContain("HACKED").doesNotContain(SENSITIVE_CAUSE);
  }

  @Test
  void sensitiveCauseNeverLeaksIntoDocument() {
    JoinExecuteFailure failure = JoinExecuteFailure.of(JoinExecuteFailure.Code.SOURCE_FAILED, "join-9", Side.LEFT,
        JoinExecuteFailure.STAGE_PROBE,
        executeFacts(2, 2, 2, 3, List.of(sideFacts(Side.LEFT, 1, 1, 2), sideFacts(Side.RIGHT, 1, 1, 1))),
        new RuntimeException("jdbc:mysql://db.internal:3306 " + SENSITIVE_CAUSE));
    String raw = jsonString(QueryDiagnosticsFactory.forJoinExecuteFailure(failure));
    assertThat(raw).doesNotContain(SENSITIVE_CAUSE).doesNotContain("db.internal");
    assertThat(raw).contains(JoinExecuteFailure.Code.SOURCE_FAILED.message());
  }

  /** Directly constructed join-execute success record; columns/rows carry the sensitive marker to prove non-leak. */
  private static JoinExecuteResult joinExecuteResult(String completeness) {
    JoinExecuteFailure.Facts facts = executeFacts(2, 2, 2, 4,
        List.of(sideFacts(Side.LEFT, 1, 1, 2), sideFacts(Side.RIGHT, 1, 1, 2)));
    return new JoinExecuteResult("join-1", JoinExecuteResult.STATE_COMPLETED, JoinType.INNER, 50,
        List.of(new OutputColumn("left.ord", Side.LEFT, "ord", SENSITIVE_MARKER)),
        List.of(Map.of("ord", SENSITIVE_MARKER)), 3L, 99L, 7L, 11L, completeness, false, facts);
  }
}
