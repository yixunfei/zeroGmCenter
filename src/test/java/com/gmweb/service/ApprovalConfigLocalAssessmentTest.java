package com.gmweb.service;

import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Configuration;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Network;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Ownership;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Secret;
import com.gmweb.approvaltarget.owner.ConfigLocalReadFixture;
import com.gmweb.service.ApprovalConfigLocalReader.Completed;
import com.gmweb.service.ApprovalConfigLocalReader.ReadDisabled;
import com.gmweb.service.ApprovalConfigLocalReader.Unavailable;
import com.gmweb.service.LegacyApprovalEvent.Entry;
import com.gmweb.service.LegacyApprovalRecipients.Group;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import com.gmweb.service.UnauthorisedApprovalRoute.Binding;
import com.gmweb.service.UnauthorisedApprovalRoute.Channel;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static com.gmweb.service.ApprovalConfigLocalAssessment.Result.*;
import static com.gmweb.service.ApprovalConfigLocalAssessment.assess;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalConfigLocalAssessmentTest {
  private static Reference reference(long tenant, int user, String target) {
    return new Reference(tenant, user, new Binding(tenant, user, target, Channel.PRIVATE_WEBHOOK),
        Set.of(Group.APPROVER), Entry.ITEM);
  }

  private static Reference ref(long tenant, int user) {
    return reference(tenant, user, "target-" + tenant + "-" + user);
  }

  private static ApprovalConfigLocalReader reader(ConfigLocalReadFixture fixture, boolean networkAvailable) {
    return new ApprovalConfigLocalReader(fixture.gate(), fixture.bridge(networkAvailable));
  }

  @Test void comparesEachCurrentVersionAndNeverReturnsAPartialBatch() {
    try (var fixture = new ConfigLocalReadFixture()) {
      var reader = reader(fixture, true);
      var matching = assertInstanceOf(Completed.class, reader.read(42, List.of(ref(42, 7))));
      assertEquals(Secret.CURRENT, matching.owners().targets().get(0).secret());
      assertTrue(matching.owners().targets().get(0).secretBinding().orElseThrow()
          .matchesExpectedVersion(matching.targets().get(0).requests().secret().orElseThrow()));
      assertSame(ALL_VALID, assess(matching));

      var mismatch = assertInstanceOf(Completed.class, reader.read(42, List.of(ref(42, 8))));
      assertEquals(Secret.CURRENT, mismatch.owners().targets().get(0).secret());
      assertFalse(mismatch.owners().targets().get(0).secretBinding().orElseThrow()
          .matchesExpectedVersion(mismatch.targets().get(0).requests().secret().orElseThrow()));
      assertSame(ROUTE_INVALID, assess(mismatch));
      assertSame(ROUTE_INVALID, assess(reader.read(42, List.of(ref(42, 7), ref(42, 8)))));
      assertSame(ROUTE_INVALID, assess(reader.read(42, List.of(ref(42, 8), ref(42, 7)))));
    }
  }

  @Test void mapsClosedDisabledAbsentMissingRefTombstoneAndPartial() {
    ApprovalConfigLocalReader.Result disabled;
    try (var fixture = new ConfigLocalReadFixture()) {
      var reader = reader(fixture, true);
      disabled = assertInstanceOf(ReadDisabled.class, reader.read(43, List.of(ref(43, 7))));
      assertEquals(0, fixture.ownerCaptures());
      assertSame(READ_DISABLED, assess(disabled));
      assertEquals(0, fixture.ownerCaptures());
      assertEquals(1, fixture.configFinishes());

      assertSame(ROUTE_INVALID, assess(reader.read(44, List.of(ref(44, 7)))));
      assertSame(ROUTE_INVALID, assess(reader.read(42, List.of(reference(42, 7, "missing"), ref(42, 7)))));
      assertSame(ROUTE_INVALID, assess(reader.read(42, List.of(ref(42, 7), reference(42, 7, "deleted")))));

      var partial = assertInstanceOf(Completed.class, reader.read(45, List.of(ref(45, 7))));
      assertEquals(Configuration.INVALID, partial.targets().get(0).configuration());
      assertTrue(partial.targets().get(0).requests().ownership().isEmpty());
      assertTrue(partial.targets().get(0).requests().network().isPresent());
      assertTrue(partial.targets().get(0).requests().secret().isPresent());
      assertEquals(Ownership.NOT_EVALUATED, partial.owners().targets().get(0).ownership());
      assertEquals(Network.APPROVED, partial.owners().targets().get(0).network());
      assertEquals(Secret.CURRENT, partial.owners().targets().get(0).secret());
      assertSame(ROUTE_INVALID, assess(partial));
    }
    // The assessment uses the closed value and cannot reopen a gate or an owner.
    assertSame(READ_DISABLED, assess(disabled));
  }

  @Test void preservesTrustedMissingSecretAsANegative() {
    try (var fixture = new ConfigLocalReadFixture(true)) {
      var result = assertInstanceOf(Completed.class, reader(fixture, true).read(42, List.of(ref(42, 7))));
      assertTrue(result.targets().get(0).requests().secret().isPresent());
      assertEquals(Secret.MISSING, result.owners().targets().get(0).secret());
      assertTrue(result.owners().targets().get(0).secretBinding().isEmpty());
      assertSame(ROUTE_INVALID, assess(result));
    }
  }

  @Test void unavailableOwnerWinsWithNegativeFirstOrLast() {
    try (var fixture = new ConfigLocalReadFixture()) {
      var reader = reader(fixture, false);
      var missing = reference(42, 7, "missing");
      var available = ref(42, 7);
      for (var references : List.of(List.of(missing, available), List.of(available, missing))) {
        int before = fixture.ownerCaptures();
        var result = assertInstanceOf(Unavailable.class, reader.read(42, references));
        assertEquals(2, fixture.ownerCaptures() - before); // other independent owners still captured
        assertSame(PREPARE_FAILED, assess(result));
      }
    }
  }

  @Test void configExpiryAtFinishOverridesPreviouslyValidDisabledValue() throws Exception {
    try (var fixture = new ConfigLocalReadFixture()) {
      var reader = reader(fixture, true);
      assertSame(READ_DISABLED, assess(reader.read(43, List.of(ref(43, 7)))));
      fixture.pauseConfigFinish();
      var executor = Executors.newSingleThreadExecutor();
      try {
        var pending = executor.submit(() -> reader.read(43, List.of(ref(43, 7))));
        assertTrue(fixture.awaitConfigFinish());
        fixture.expireConfig();
        fixture.releaseConfigFinish();
        var expired = assertInstanceOf(Unavailable.class, pending.get(10, TimeUnit.SECONDS));
        assertSame(PREPARE_FAILED, assess(expired));
        assertEquals(0, fixture.ownerCaptures());
      } finally {
        fixture.releaseConfigFinish();
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      }
    }
  }

  @Test void nullAndUnavailableReturnOnlyFixedLocalClassifications() {
    assertSame(PREPARE_FAILED, assess(null));
    var unavailable = new ApprovalConfigLocalReader().read(42, List.of(ref(42, 7)));
    assertInstanceOf(Unavailable.class, unavailable);
    assertSame(PREPARE_FAILED, assess(unavailable));
    assertArrayEquals(new ApprovalConfigLocalAssessment.Result[] {
        READ_DISABLED, ALL_VALID, ROUTE_INVALID, PREPARE_FAILED
    }, ApprovalConfigLocalAssessment.Result.values());
    for (var result : ApprovalConfigLocalAssessment.Result.values()) assertEquals("Result", result.toString());
  }
}
