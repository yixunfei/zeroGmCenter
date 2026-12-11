package com.gmweb.service;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.Absent;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Invalid;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.ConfigRead;
import com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads;
import com.gmweb.approvaltarget.owner.ConfigLocalReadFixture;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Configuration;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Network;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Ownership;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Secret;
import com.gmweb.service.ApprovalConfigLocalReader.Completed;
import com.gmweb.service.ApprovalConfigLocalReader.ReadDisabled;
import com.gmweb.service.ApprovalConfigLocalReader.Result;
import com.gmweb.service.ApprovalConfigLocalReader.Unavailable;
import com.gmweb.service.LegacyApprovalEvent.Entry;
import com.gmweb.service.LegacyApprovalRecipients.Group;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import com.gmweb.service.UnauthorisedApprovalRoute.Binding;
import com.gmweb.service.UnauthorisedApprovalRoute.Channel;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApprovalConfigLocalReaderTest {
  private static Reference reference(long tenant, int user, String target, Entry entry) {
    return new Reference(tenant, user, new Binding(tenant, user, target, Channel.PRIVATE_WEBHOOK),
        Set.of(Group.APPROVER), entry);
  }
  private static Reference ref(long tenant, int user) {
    return reference(tenant, user, "target-" + tenant + "-" + user, Entry.ITEM);
  }
  private static ApprovalConfigLocalReader reader(ConfigLocalReadFixture fixture) {
    return new ApprovalConfigLocalReader(fixture.gate(), fixture.bridge(true));
  }
  private static Completed completed(Result result) { return assertInstanceOf(Completed.class, result); }
  private static void unavailable(Result result) {
    var failed = assertInstanceOf(Unavailable.class, result);
    assertEquals("CONFIG_LOCAL_READ_UNAVAILABLE", failed.code());
    assertEquals("Unavailable", failed.toString());
  }
  private static void empty(Completed result, int index) {
    var plan = result.targets().get(index);
    assertEquals(Configuration.INVALID, plan.configuration());
    assertTrue(plan.requests().ownership().isEmpty());
    assertTrue(plan.requests().network().isEmpty());
    assertTrue(plan.requests().secret().isEmpty());
    var copy = result.owners().targets().get(index);
    assertEquals(Ownership.NOT_EVALUATED, copy.ownership());
    assertEquals(Network.NOT_EVALUATED, copy.network());
    assertEquals(Secret.NOT_EVALUATED, copy.secret());
  }

  @Test void completedKeepsMultipleReferencesAndTheSameConfigWithClosedOwners() {
    try (var fixture = new ConfigLocalReadFixture()) {
      Reference one = ref(42, 7), two = ref(42, 8);
      Reference history = reference(42, 7, "target-42-7", Entry.HISTORY);
      List<Reference> references = new ArrayList<>(List.of(two, one, history));
      var result = completed(reader(fixture).read(42, references));
      references.clear();
      assertEquals("Completed", result.toString());
      assertEquals(42, result.source().tenantId());
      var present = assertInstanceOf(Present.class, result.fact());
      assertEquals(2, present.binding().candidates().size());
      assertEquals(Set.of("deleted"), present.binding().tombstones());
      assertThrows(UnsupportedOperationException.class, () -> present.binding().candidates().clear());
      assertThrows(UnsupportedOperationException.class, () -> result.targets().clear());
      assertEquals(3, result.targets().size());
      assertSame(two, result.targets().get(0).reference());
      assertSame(one, result.targets().get(1).reference());
      assertSame(history, result.targets().get(2).reference());
      for (int i = 0; i < 3; i++) {
        assertEquals(Configuration.VALID, result.targets().get(i).configuration());
        var copy = result.owners().targets().get(i);
        assertEquals(Ownership.VALID, copy.ownership());
        assertEquals(Network.APPROVED, copy.network());
        assertEquals(Secret.CURRENT, copy.secret());
        assertEquals(result.targets().get(i).requests().ownership().orElseThrow(),
            copy.ownershipBinding().orElseThrow().request());
      }
      // A differing current version is retained as a fact for a future reducer, not evaluated here.
      assertEquals("different-version", result.owners().targets().get(0).secretBinding().orElseThrow().currentVersion());
      assertEquals(3, fixture.ownerCaptures());
      assertEquals(3, fixture.ownerFinishes());
      assertEquals(1, fixture.configFinishes());
      fixture.assertConfigQuotaAvailable(42);
      fixture.assertOwnerQuotaAvailable();
    }
  }

  @Test void disabledAbsentMissingTombstoneAndUnrelatedPartialKeepTheirValues() {
    try (var fixture = new ConfigLocalReadFixture()) {
      var disabled = assertInstanceOf(ReadDisabled.class, reader(fixture).read(43, List.of(ref(43, 7))));
      assertFalse(disabled.fact().binding().enabled());
      assertEquals("ReadDisabled", disabled.toString());
      assertEquals(0, fixture.ownerCaptures());
      var absent = completed(reader(fixture).read(44, List.of(ref(44, 7))));
      assertInstanceOf(Absent.class, absent.fact());
      empty(absent, 0);
      assertTrue(absent.owners().sources().isEmpty());
      var missing = completed(reader(fixture).read(42, List.of(
          reference(42, 7, "missing", Entry.ITEM), reference(42, 7, "deleted", Entry.ITEM), ref(42, 8))));
      empty(missing, 0); empty(missing, 1);
      assertEquals(Configuration.VALID, missing.targets().get(2).configuration());
      var partial = completed(reader(fixture).read(45, List.of(ref(45, 8))));
      assertInstanceOf(Invalid.class, partial.fact());
      empty(partial, 0);
      assertTrue(partial.owners().sources().isEmpty());
      assertEquals(4, fixture.configFinishes());
      fixture.assertConfigQuotaAvailable(42);
      fixture.assertOwnerQuotaAvailable();
    }
  }

  @Test void partialReadsIndependentDependenciesAndUnavailableOverridesAnotherInvalidTarget() {
    try (var fixture = new ConfigLocalReadFixture()) {
      var partial = completed(reader(fixture).read(45, List.of(ref(45, 7), ref(45, 8))));
      assertEquals(Configuration.INVALID, partial.targets().get(0).configuration());
      assertTrue(partial.targets().get(0).requests().ownership().isEmpty());
      assertTrue(partial.targets().get(0).requests().network().isPresent());
      assertTrue(partial.targets().get(0).requests().secret().isPresent());
      assertEquals(Ownership.NOT_EVALUATED, partial.owners().targets().get(0).ownership());
      assertEquals(Network.APPROVED, partial.owners().targets().get(0).network());
      assertEquals(Secret.CURRENT, partial.owners().targets().get(0).secret());
      empty(partial, 1);
      assertEquals(2, fixture.ownerCaptures());
      int before = fixture.ownerCaptures();
      var noNetwork = new ApprovalConfigLocalReader(fixture.gate(), fixture.bridge(false));
      unavailable(noNetwork.read(42, List.of(reference(42, 7, "missing", Entry.ITEM), ref(42, 8))));
      assertEquals(2, fixture.ownerCaptures() - before); // ownership and secret still evaluated
      assertEquals(2, fixture.configFinishes());
      fixture.assertConfigQuotaAvailable(42);
      fixture.assertOwnerQuotaAvailable();
      completed(reader(fixture).read(42, List.of(ref(42, 7))));
    }
  }

  @Test void configExpiryAtFinishOverridesCompletedAndEveryNegativeWithAValidControl() throws Exception {
    // The clock pauses specifically inside CONFIG finish, after view and the concrete bridge returned.
    for (long tenant : new long[] {42, 43, 44, 45}) {
      try (var fixture = new ConfigLocalReadFixture()) {
        fixture.pauseConfigFinish();
        var executor = Executors.newSingleThreadExecutor();
        try {
          Future<Result> pending = executor.submit(() -> reader(fixture).read(tenant, List.of(ref(tenant, 7))));
          assertTrue(fixture.awaitConfigFinish());
          if (tenant == 42) {
            assertEquals(3, fixture.ownerCaptures());
            assertEquals(3, fixture.ownerFinishes());
            fixture.assertOwnerQuotaAvailable(); // all three already released before CONFIG finish
          }
          if (tenant == 43 || tenant == 44) assertEquals(0, fixture.ownerCaptures());
          fixture.expireConfig(); // authenticated upper == original notAfter
          fixture.releaseConfigFinish();
          unavailable(pending.get(10, TimeUnit.SECONDS));
          assertEquals(1, fixture.configFinishes());
          fixture.republishConfig(); // a new bootstrap under a later valid lease
          fixture.assertConfigQuotaAvailable(tenant);
          Result next = reader(fixture).read(tenant, List.of(ref(tenant, 7)));
          if (tenant == 43) assertInstanceOf(ReadDisabled.class, next);
          else completed(next);
        } finally {
          fixture.releaseConfigFinish(); executor.shutdownNow();
          assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
      }
    }
    try (var fixture = new ConfigLocalReadFixture()) {
      fixture.pauseConfigFinish();
      var executor = Executors.newSingleThreadExecutor();
      try {
        Future<Result> pending = executor.submit(() -> reader(fixture).read(42, List.of(ref(42, 7))));
        assertTrue(fixture.awaitConfigFinish());
        fixture.assertOwnerQuotaAvailable();
        fixture.releaseConfigFinish(); // same boundary, valid original lease
        completed(pending.get(10, TimeUnit.SECONDS));
        fixture.assertConfigQuotaAvailable(42);
      } finally {
        fixture.releaseConfigFinish(); executor.shutdownNow();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      }
    }
  }

  @Test void bridgeErrorStillFinishesConfigAndReleasesCapturedQuota() {
    try (var fixture = new ConfigLocalReadFixture()) {
      fixture.failThirdOwnerCaptureWithError();
      unavailable(reader(fixture).read(42, List.of(ref(42, 7))));
      assertEquals(3, fixture.ownerCaptures());
      assertEquals(1, fixture.configFinishes());
      fixture.clearOwnerError();
      fixture.assertOwnerQuotaAvailable();
      fixture.assertConfigQuotaAvailable(42);
      completed(reader(fixture).read(42, List.of(ref(42, 7))));
    }
  }

  @Test void defaultsAndBoundedInputFailBeforeCaptureAndDoNotLeakDetails() {
    unavailable(new ApprovalConfigLocalReader().read(42, List.of(ref(42, 7))));
    try (var fixture = new ConfigLocalReadFixture()) {
      var reader = reader(fixture);
      unavailable(reader.read(0, List.of(ref(42, 7))));
      unavailable(reader.read(42, List.of()));
      unavailable(reader.read(42, Collections.singletonList(null)));
      unavailable(reader.read(42, List.of(ref(45, 7))));
      List<Reference> tooLarge = new AbstractList<>() {
        @Override public int size() { return 101; }
        @Override public Reference get(int index) { throw new AssertionError("must not inspect"); }
        @Override public Iterator<Reference> iterator() { throw new AssertionError("must not iterate"); }
      };
      unavailable(reader.read(42, tooLarge));
      List<Reference> fails = new AbstractList<>() {
        @Override public int size() { return 1; }
        @Override public Reference get(int index) { throw new IllegalStateException("sensitive input"); }
      };
      unavailable(reader.read(42, fails));
      assertEquals(0, fixture.ownerCaptures());
      assertEquals(0, fixture.configFinishes());
      fixture.assertConfigQuotaAvailable(42);
    }
  }

  @Test void narrowTestOnlySubstitutesCoverViewAndCloseExceptionPaths() {
    try (var fixture = new ConfigLocalReadFixture()) {
      var gate = mock(ApprovalConfigPublicationGate.class);
      when(gate.open(43)).thenThrow(new IllegalStateException("private open"));
      unavailable(new ApprovalConfigLocalReader(gate, fixture.bridge(true)).read(43, List.of(ref(43, 7))));
      reset(gate);
      var read = spy(assertInstanceOf(ConfigRead.class, fixture.gate().open(43)));
      when(gate.open(43)).thenReturn(read);
      doThrow(new IllegalStateException("private view")).when(read).view();
      unavailable(new ApprovalConfigLocalReader(gate, fixture.bridge(true)).read(43, List.of(ref(43, 7))));
      verify(read, times(1)).view(); verify(read, never()).finishRead(); verify(read, times(1)).close();
      fixture.assertConfigQuotaAvailable(43); // close on the spy released the real captured read

      reset(gate);
      read = spy(assertInstanceOf(ConfigRead.class, fixture.gate().open(43)));
      when(gate.open(43)).thenReturn(read);
      doAnswer(call -> { call.callRealMethod(); throw new IllegalStateException("private close"); }).when(read).close();
      unavailable(new ApprovalConfigLocalReader(gate, fixture.bridge(true)).read(43, List.of(ref(43, 7))));
      var order = inOrder(read);
      order.verify(read).view(); order.verify(read).finishRead(); order.verify(read).close();
      verifyNoMoreInteractions(read);
      fixture.assertConfigQuotaAvailable(43); // injected error is after the real close, not a failing Store close

      reset(gate);
      read = spy(assertInstanceOf(ConfigRead.class, fixture.gate().open(43)));
      when(gate.open(43)).thenReturn(read);
      doThrow(new IllegalStateException("private finish")).when(read).finishRead();
      unavailable(new ApprovalConfigLocalReader(gate, fixture.bridge(true)).read(43, List.of(ref(43, 7))));
      order = inOrder(read);
      order.verify(read).view(); order.verify(read).finishRead(); order.verify(read).close();
      verifyNoMoreInteractions(read);
      assertEquals(0, fixture.ownerCaptures());
      fixture.assertConfigQuotaAvailable(43);
    }
  }
}
