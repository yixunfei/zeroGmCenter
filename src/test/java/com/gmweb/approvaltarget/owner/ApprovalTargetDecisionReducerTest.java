package com.gmweb.approvaltarget.owner;

import static com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class ApprovalTargetDecisionReducerTest {
  private static TargetAssessment assessment(Configuration c, Ownership o, Network n, Secret s) {
    return new TargetAssessment(c, o, n, s);
  }
  private static TargetAssessment good() {
    return assessment(Configuration.VALID, Ownership.VALID, Network.APPROVED, Secret.CURRENT);
  }

  @Test void unavailableWinsRegardlessOfOrderAndAnyValidTargetsAreNotPlanned() {
    var invalid = assessment(Configuration.VALID, Ownership.INVALID, Network.APPROVED, Secret.CURRENT);
    var unavailable = assessment(Configuration.VALID, Ownership.VALID, Network.UNAVAILABLE, Secret.CURRENT);
    assertEquals(Decision.PREPARE_FAILED, reduce(List.of(invalid, unavailable, good())));
    assertEquals(Decision.PREPARE_FAILED, reduce(List.of(good(), unavailable, invalid)));
    assertEquals(Decision.PREPARE_FAILED, reduce(List.of(assessment(Configuration.VALID,
        Ownership.INVALID, Network.UNAVAILABLE, Secret.MISSING))));
    assertEquals(Decision.ALL_VALID, reduce(List.of(good(), good())));
  }

  @Test void missingDeniedAndInvalidRequireNoUnavailable() {
    assertEquals(Decision.ROUTE_INVALID, reduce(List.of(good(),
        assessment(Configuration.VALID, Ownership.VALID, Network.APPROVED, Secret.MISSING))));
    assertEquals(Decision.ROUTE_INVALID, reduce(List.of(
        assessment(Configuration.VALID, Ownership.VALID, Network.DENIED, Secret.CURRENT))));
    assertEquals(Decision.ROUTE_INVALID, reduce(List.of(
        assessment(Configuration.VALID, Ownership.VALID, Network.APPROVED, Secret.INVALID))));
    assertEquals(Decision.ROUTE_INVALID, reduce(List.of(
        assessment(Configuration.INVALID, Ownership.NOT_EVALUATED, Network.NOT_EVALUATED, Secret.NOT_EVALUATED))));
    assertEquals(Decision.PREPARE_FAILED, reduce(List.of(
        assessment(Configuration.INVALID, Ownership.NOT_EVALUATED, Network.UNAVAILABLE, Secret.NOT_EVALUATED))));
  }

  @Test void emptyNullContradictionsAndTooManyAlwaysClose() {
    assertEquals(Decision.PREPARE_FAILED, reduce(null));
    assertEquals(Decision.PREPARE_FAILED, reduce(List.of()));
    assertEquals(Decision.PREPARE_FAILED, reduce(Arrays.asList(good(), null)));
    assertEquals(Decision.PREPARE_FAILED, reduce(List.of(assessment(null, Ownership.VALID,
        Network.APPROVED, Secret.CURRENT))));
    assertEquals(Decision.PREPARE_FAILED, reduce(List.of(assessment(Configuration.VALID, null,
        Network.APPROVED, Secret.CURRENT))));
    assertEquals(Decision.PREPARE_FAILED, reduce(List.of(assessment(Configuration.VALID,
        Ownership.NOT_EVALUATED, Network.APPROVED, Secret.CURRENT))));
    assertEquals(Decision.ALL_VALID, reduce(Collections.nCopies(100, good())));
    assertEquals(Decision.PREPARE_FAILED, reduce(Collections.nCopies(101, good())));
    assertEquals("Decision", Decision.ALL_VALID.toString());
  }
}
