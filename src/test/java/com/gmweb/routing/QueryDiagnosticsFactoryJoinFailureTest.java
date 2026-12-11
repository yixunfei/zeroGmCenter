package com.gmweb.routing;

import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.SENSITIVE_MARKER;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.executeFacts;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.fieldNames;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.jsonString;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.sideEvidence;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.sideFacts;
import static com.gmweb.routing.QueryDiagnosticsFactoryFixtures.toJson;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.QueryDiagnosticsFactory.QueryDiagnostics;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Join failure chains of H07-QUERY-DIAGNOSTICS-FACTORY D01: the closed execute (design §6 Pair A/B/C), describe
 * and plan code sets, vocabulary omissions and the real-zero versus unprovable-zero distinction. Fact records are
 * directly constructed fixtures; only the input-to-output mapping is asserted.
 */
class QueryDiagnosticsFactoryJoinFailureTest {

  @Test
  void executeEveryCodeProjectsLiteralFixedMessageAndState() {
    for (JoinExecuteFailure.Code code : JoinExecuteFailure.Code.values()) {
      QueryDiagnostics diagnostics = QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(code,
          "join-x", Side.LEFT, JoinExecuteFailure.STAGE_BUILD,
          executeFacts(1, 2, 2, 3, List.of(sideFacts(Side.LEFT, 1, 1, 2), sideFacts(Side.RIGHT, 1, 1, 1))), null));
      JsonNode json = toJson(diagnostics);
      assertThat(json.get("targetCount").asInt()).isEqualTo(2);

      JsonNode failure = json.get("failure");
      assertThat(fieldNames(failure)).containsExactlyInAnyOrder("code", "message", "side", "stage", "state",
          "joinId", "fieldsCalls", "leaseAttempts", "rowQueries", "sideFacts");
      assertThat(failure.get("code").asText()).isEqualTo(code.code());
      assertThat(failure.get("message").asText()).isEqualTo(code.message());
      assertThat(failure.get("state").asText()).isEqualTo(code.state().name());
      assertThat(failure.get("side").asText()).isEqualTo("LEFT");
      assertThat(failure.get("stage").asText()).isEqualTo("build");
    }
  }

  @Test
  void executeStageWhitelistKeepsFiveStagesAndOmitsForeign() {
    for (String stage : List.of(JoinExecuteFailure.STAGE_EXECUTE, JoinExecuteFailure.STAGE_OPEN,
        JoinExecuteFailure.STAGE_BUILD, JoinExecuteFailure.STAGE_PROBE, JoinExecuteFailure.STAGE_TERMINAL)) {
      JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
          JoinExecuteFailure.Code.BUDGET, "join-s", null, stage,
          executeFacts(0, 0, 0, 0, List.of(sideFacts(Side.LEFT, 0, 0, 0), sideFacts(Side.RIGHT, 0, 0, 0))), null)))
          .get("failure");
      assertThat(failure.get("stage").asText()).isEqualTo(stage);
    }

    JsonNode foreign = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
        JoinExecuteFailure.Code.BUDGET, "join-s", null, "handover",
        executeFacts(0, 0, 0, 0, List.of(sideFacts(Side.LEFT, 0, 0, 0), sideFacts(Side.RIGHT, 0, 0, 0))), null)))
        .get("failure");
    assertThat(foreign.has("stage")).isFalse();
    assertThat(foreign.get("code").asText()).isEqualTo("JOIN_BUDGET");

    JsonNode missing = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
        JoinExecuteFailure.Code.BUDGET, "join-s", null, null,
        executeFacts(0, 0, 0, 0, List.of(sideFacts(Side.LEFT, 0, 0, 0), sideFacts(Side.RIGHT, 0, 0, 0))), null)))
        .get("failure");
    assertThat(missing.has("stage")).isFalse();
  }

  @Test
  void executePairARealTwoSidesRealZeroCountersAreReported() {
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
        JoinExecuteFailure.Code.INPUT_INCOMPLETE, "join-a", null, JoinExecuteFailure.STAGE_EXECUTE,
        executeFacts(0, 0, 0, 0, List.of(sideFacts(Side.LEFT, 0, 0, 0), sideFacts(Side.RIGHT, 0, 0, 0))), null)))
        .get("failure");
    assertThat(failure.get("fieldsCalls").asInt()).isEqualTo(0);
    assertThat(failure.get("leaseAttempts").asInt()).isEqualTo(0);
    assertThat(failure.get("rowQueries").asInt()).isEqualTo(0);

    JsonNode sideFacts = failure.get("sideFacts");
    assertThat(sideFacts).hasSize(2);
    assertThat(fieldNames(sideFacts.get(0))).containsExactlyInAnyOrder(
        "side", "leaseAttempts", "dispatches", "rowQueries");
    assertThat(sideFacts.get(0).get("side").asText()).isEqualTo("LEFT");
    assertThat(sideFacts.get(0).get("leaseAttempts").asInt()).isEqualTo(0);
    assertThat(sideFacts.get(0).get("dispatches").asInt()).isEqualTo(0);
    assertThat(sideFacts.get(0).get("rowQueries").asInt()).isEqualTo(0);
    assertThat(sideFacts.get(1).get("side").asText()).isEqualTo("RIGHT");
  }

  @Test
  void executePairBEmptySidesOmitsUnprovableCountsButKeepsIdentity() {
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
        JoinExecuteFailure.Code.CANCELLED, "join-b", null, JoinExecuteFailure.STAGE_EXECUTE,
        executeFacts(0, 0, 0, 0, List.of()), null))).get("failure");
    assertThat(fieldNames(failure)).containsExactlyInAnyOrder("code", "message", "stage", "state", "joinId");
    assertThat(failure.get("code").asText()).isEqualTo("JOIN_CANCELLED");
    assertThat(failure.get("state").asText()).isEqualTo("CANCELLED");
    assertThat(failure.get("joinId").asText()).isEqualTo("join-b");
    assertThat(failure.has("fieldsCalls")).isFalse();
    assertThat(failure.has("leaseAttempts")).isFalse();
    assertThat(failure.has("rowQueries")).isFalse();
    assertThat(failure.has("sideFacts")).isFalse();
  }

  @Test
  void executePairCRealSidesWithEmptyJoinIdOmitsOnlyIdentifier() {
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
        JoinExecuteFailure.Code.SCHEMA_DRIFT, "", Side.RIGHT, JoinExecuteFailure.STAGE_PROBE,
        executeFacts(2, 4, 4, 5, List.of(sideFacts(Side.LEFT, 2, 2, 3), sideFacts(Side.RIGHT, 2, 2, 2))), null)))
        .get("failure");
    assertThat(fieldNames(failure)).containsExactlyInAnyOrder("code", "message", "side", "stage", "state",
        "fieldsCalls", "leaseAttempts", "rowQueries", "sideFacts");
    assertThat(failure.get("fieldsCalls").asInt()).isEqualTo(2);
    assertThat(failure.get("leaseAttempts").asInt()).isEqualTo(4);
    assertThat(failure.get("rowQueries").asInt()).isEqualTo(5);
    assertThat(failure.get("sideFacts")).hasSize(2);
    assertThat(failure.get("sideFacts").get(1).get("rowQueries").asInt()).isEqualTo(2);
  }

  @Test
  void executeUnprovenSidesShapeOmitsSideFactsAndCounts() {
    // A single-side shape is neither the real two sides nor the recognizable defensive form (design §6.6).
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
        JoinExecuteFailure.Code.TIMEOUT, "join-u", null, JoinExecuteFailure.STAGE_EXECUTE,
        executeFacts(1, 1, 1, 1, List.of(sideFacts(Side.LEFT, 1, 1, 1))), null))).get("failure");
    assertThat(failure.has("sideFacts")).isFalse();
    assertThat(failure.has("fieldsCalls")).isFalse();
    assertThat(failure.has("leaseAttempts")).isFalse();
    assertThat(failure.has("rowQueries")).isFalse();
    assertThat(failure.get("code").asText()).isEqualTo("JOIN_TIMEOUT");
  }

  @Test
  void executeNullFactsOmitsCountsButKeepsCodeStageSideJoinId() {
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
        JoinExecuteFailure.Code.CURSOR_UNSUPPORTED, "join-n", Side.RIGHT, JoinExecuteFailure.STAGE_OPEN, null,
        null))).get("failure");
    assertThat(fieldNames(failure)).containsExactlyInAnyOrder(
        "code", "message", "side", "stage", "state", "joinId");
    assertThat(failure.get("side").asText()).isEqualTo("RIGHT");
  }

  @Test
  void executeFailedSideNullIsOmitted() {
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(JoinExecuteFailure.of(
        JoinExecuteFailure.Code.REVOKED, "join-v", null, JoinExecuteFailure.STAGE_TERMINAL,
        executeFacts(1, 1, 1, 1, List.of(sideFacts(Side.LEFT, 1, 1, 1), sideFacts(Side.RIGHT, 1, 0, 0))), null)))
        .get("failure");
    assertThat(failure.has("side")).isFalse();
  }

  @Test
  void executeForeignCodeOmitsWholeFailure() {
    JoinExecuteFailure foreign = new JoinExecuteFailure(JoinExecuteFailure.Code.BUDGET, "join-f", null,
        JoinExecuteFailure.STAGE_EXECUTE, executeFacts(0, 0, 0, 0, List.of()), null) {
      @Override public String code() {
        return "JOIN_NOT_A_CODE";
      }
    };
    JsonNode json = toJson(QueryDiagnosticsFactory.forJoinExecuteFailure(foreign));
    assertThat(fieldNames(json)).containsExactlyInAnyOrder("schemaVersion", "scope", "targetCount");
    assertThat(json.get("targetCount").asInt()).isEqualTo(2);
  }

  @Test
  void describeEveryCodeProjectsLiteralFixedMessageAndState() {
    for (JoinDescribeFailure.Code code : JoinDescribeFailure.Code.values()) {
      JsonNode json = toJson(QueryDiagnosticsFactory.forJoinDescribeFailure(JoinDescribeFailure.of(code, "join-d",
          Side.LEFT, 2, 2, 0, 512,
          List.of(sideEvidence(Side.LEFT, 1, 1, 0), sideEvidence(Side.RIGHT, 1, 1, 0)), null)));
      assertThat(json.get("targetCount").asInt()).isEqualTo(2);

      JsonNode failure = json.get("failure");
      assertThat(fieldNames(failure)).containsExactlyInAnyOrder("code", "message", "side", "state", "joinId",
          "fieldsCalls", "leaseAttempts", "rowQueries", "usedBytes", "describeSideFacts");
      assertThat(failure.get("code").asText()).isEqualTo(code.code());
      assertThat(failure.get("message").asText()).isEqualTo(code.message());
      assertThat(failure.get("state").asText()).isEqualTo(code.state().name());
      assertThat(failure.get("fieldsCalls").asInt()).isEqualTo(2);
      assertThat(failure.get("leaseAttempts").asInt()).isEqualTo(2);
      assertThat(failure.get("rowQueries").asInt()).isEqualTo(0);
    }
  }

  @Test
  void describeUsedBytesOnlyWhenPositive() {
    JsonNode spent = toJson(QueryDiagnosticsFactory.forJoinDescribeFailure(JoinDescribeFailure.of(
        JoinDescribeFailure.Code.BUDGET, "join-d", null, 1, 1, 0, 512, List.of(), null))).get("failure");
    assertThat(spent.get("usedBytes").asLong()).isEqualTo(512L);

    JsonNode zero = toJson(QueryDiagnosticsFactory.forJoinDescribeFailure(JoinDescribeFailure.of(
        JoinDescribeFailure.Code.BUDGET, "join-d", null, 1, 1, 0, 0, List.of(), null))).get("failure");
    assertThat(zero.has("usedBytes")).isFalse();
  }

  @Test
  void describeSideFactsCarryOnlyWhitelistAndNeverPhysicalEvidence() {
    QueryDiagnostics diagnostics = QueryDiagnosticsFactory.forJoinDescribeFailure(JoinDescribeFailure.of(
        JoinDescribeFailure.Code.CONTRACT_MISMATCH, "join-d", Side.RIGHT, 2, 2, 0, 1024,
        List.of(sideEvidence(Side.LEFT, 1, 1, 0), sideEvidence(Side.RIGHT, 1, 1, 0)), null));
    JsonNode describeSideFacts = toJson(diagnostics).get("failure").get("describeSideFacts");
    assertThat(describeSideFacts).hasSize(2);
    assertThat(fieldNames(describeSideFacts.get(0))).containsExactlyInAnyOrder(
        "side", "fields", "leaseAttempts", "rowQueries");
    assertThat(describeSideFacts.get(0).get("side").asText()).isEqualTo("LEFT");
    assertThat(describeSideFacts.get(0).get("fields").asInt()).isEqualTo(1);
    assertThat(describeSideFacts.get(0).get("leaseAttempts").asInt()).isEqualTo(1);
    assertThat(describeSideFacts.get(0).get("rowQueries").asInt()).isEqualTo(0);

    String raw = jsonString(diagnostics);
    assertThat(raw).doesNotContain(SENSITIVE_MARKER).doesNotContain("INT UNSIGNED")
        .doesNotContain("describedColumns").doesNotContain("connectionVersion").doesNotContain("sideStatus");
  }

  @Test
  void describeEmptySidesOmitsSectionButKeepsRealGlobalCounts() {
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinDescribeFailure(JoinDescribeFailure.of(
        JoinDescribeFailure.Code.SOURCE_FAILED, "join-d", Side.LEFT, 2, 1, 0, 256, List.of(), null)))
        .get("failure");
    assertThat(failure.has("describeSideFacts")).isFalse();
    assertThat(failure.get("fieldsCalls").asInt()).isEqualTo(2);
    assertThat(failure.get("leaseAttempts").asInt()).isEqualTo(1);
    assertThat(failure.get("rowQueries").asInt()).isEqualTo(0);
    assertThat(failure.get("usedBytes").asLong()).isEqualTo(256L);
  }

  @Test
  void describeFailedSideNullIsOmitted() {
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinDescribeFailure(JoinDescribeFailure.of(
        JoinDescribeFailure.Code.TIMEOUT, "join-d", null, 1, 1, 0, 0, List.of(), null))).get("failure");
    assertThat(failure.has("side")).isFalse();
  }

  @Test
  void describeForeignCodeOmitsWholeFailure() {
    JoinDescribeFailure foreign = new JoinDescribeFailure(JoinDescribeFailure.Code.BUDGET, "join-f", null, 1, 1, 0,
        0, List.of(), null) {
      @Override public String code() {
        return "MULTI_TARGET_BUDGET";
      }
    };
    JsonNode json = toJson(QueryDiagnosticsFactory.forJoinDescribeFailure(foreign));
    assertThat(fieldNames(json)).containsExactlyInAnyOrder("schemaVersion", "scope", "targetCount");
  }

  @Test
  void planEveryCodeProjectsOnlyItsWhitelistedFields() {
    for (JoinRejection.Code code : JoinRejection.Code.values()) {
      JsonNode json = toJson(QueryDiagnosticsFactory.forJoinPlanRejection(
          JoinRejection.of(code, "join-p", Side.LEFT)));
      assertThat(json.get("targetCount").asInt()).isEqualTo(2);

      JsonNode failure = json.get("failure");
      assertThat(fieldNames(failure)).containsExactlyInAnyOrder("code", "message", "side", "joinId");
      assertThat(failure.get("code").asText()).isEqualTo(code.code());
      assertThat(failure.get("message").asText()).isEqualTo(code.message());
      assertThat(failure.get("side").asText()).isEqualTo("LEFT");
      assertThat(failure.get("joinId").asText()).isEqualTo("join-p");
    }
  }

  @Test
  void planCursorUnsupportedCarriesRightSide() {
    // P-1 (design §4.4.1): the planning vocabulary keeps every legal code with its real side.
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinPlanRejection(
        JoinRejection.of(JoinRejection.Code.CURSOR_UNSUPPORTED, "join-p", Side.RIGHT))).get("failure");
    assertThat(failure.get("code").asText()).isEqualTo("JOIN_CURSOR_UNSUPPORTED");
    assertThat(failure.get("side").asText()).isEqualTo("RIGHT");
  }

  @Test
  void planFailedSideNullIsOmitted() {
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinPlanRejection(
        JoinRejection.of(JoinRejection.Code.REQUEST_INVALID, "join-p", null))).get("failure");
    assertThat(fieldNames(failure)).containsExactlyInAnyOrder("code", "message", "joinId");
  }

  @Test
  void planEmptyJoinIdIsOmitted() {
    // P-3 (design §4.4.1): an empty identifier is hidden, the rest of the whitelisted failure stays.
    JsonNode failure = toJson(QueryDiagnosticsFactory.forJoinPlanRejection(
        JoinRejection.of(JoinRejection.Code.FORBIDDEN, "", Side.LEFT))).get("failure");
    assertThat(fieldNames(failure)).containsExactlyInAnyOrder("code", "message", "side");
  }

  @Test
  void planForeignCodeOmitsWholeFailure() {
    // N-2 (design §4.4.1): a code of the execute vocabulary must not pass the planning chain.
    JoinRejection foreign = new JoinRejection(JoinRejection.Code.FORBIDDEN, "join-f", Side.LEFT) {
      @Override public String code() {
        return "JOIN_TIMEOUT";
      }
    };
    JsonNode json = toJson(QueryDiagnosticsFactory.forJoinPlanRejection(foreign));
    assertThat(fieldNames(json)).containsExactlyInAnyOrder("schemaVersion", "scope", "targetCount");
    assertThat(json.get("targetCount").asInt()).isEqualTo(2);
  }
}
