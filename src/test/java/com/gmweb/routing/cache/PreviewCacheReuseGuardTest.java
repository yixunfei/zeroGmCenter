package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.key;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitKind;
import com.gmweb.routing.cache.PreviewCacheCoordinator.CommitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Registration;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Settings;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.BlockingGate;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.ControlledChain;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.MutableClock;
import com.gmweb.routing.cache.PreviewCacheReuseGuard.Reused;
import com.gmweb.service.FieldPolicyService.Action;
import com.gmweb.service.FieldPolicyService.Decision;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

/**
 * H07-PREVIEW-CACHE-REUSE D01: the independent frame-B reuse gate over the real planner,
 * real policy capture, real key factory and real publication carrier. Every candidate here
 * is produced by a real computation through the real coordinator. These tests prove: a HIT
 * reviews its own frame B with a genuinely new prepare and a fresh S_B capture while
 * performing zero source reads; candidates from another tenant/subject/key are refused
 * before any policy comparison; a VIEW or SEARCH-only policy change, a stamp change, an
 * authorization denial and a deliberately-unchanged-policy schema change between A and B
 * each refuse the candidate with the real exception or a fixed message; and the waiter
 * choreography — await the bound candidate, run one's own B, commit, and project only
 * after COMMITTED — with a cancellation during B refusing the commit and a real B failure
 * propagating its original cause, the waiter seat always released in finally.
 */
class PreviewCacheReuseGuardTest {

  private static final long T0 = 1_000_000L;
  private static final Decision BASE = new Decision(true, false, null, null);

  /** HIT: the candidate passes its own frame-B recheck; three prepares total, exactly one source read. */
  @Test
  void hitReviewsItsOwnFrameBWithZeroSourceReadsAndFreshProjection() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("hit", List.of(row("p_name", "玩家甲")));
    PreviewCacheReuseGuard guard =
        new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);
    PreviewCacheCoordinator coordinator =
        new PreviewCacheCoordinator(Settings.defaults(), new MutableClock(T0));

    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), "hit");
    PreviewCachePublication publication =
        PreviewCachePublication.fromOutcome(TENANT, "hit", chain.computation.complete(frame));
    var slot = coordinator.registerOrJoin(TENANT, key(TENANT, "hit")).slot();
    try {
      assertThat(coordinator.decideSuccess(slot, publication)).isTrue();
      PreviewCachePublication candidate = coordinator.lookup(TENANT, key(TENANT, "hit"));
      assertThat(candidate).isSameAs(publication);

      Reused reused = guard.review(TENANT, "hit", frame, candidate);
      var response = reused.toResponse();
      assertThat(response.rows()).isEqualTo(List.of(Map.of("name", "玩家甲")));
      assertThat(response.fields()).hasSize(1);
      assertThat(response.truncated()).isFalse();
      assertThat(response.completeness()).isEqualTo("COMPLETE");
      assertThat(response.elapsedMs()).isZero(); // historical 0, never recomputed

      verify(chain.routing, times(3)).resolveForPlan(any()); // A + F + one genuine B
      verify(chain.access, times(1)).read(anyLong(), any(), anyString()); // only the leader's D
      verifyNoMoreInteractions(chain.access); // the gate owns no data access at all
    } finally {
      coordinator.finallyRelease(slot);
    }
  }

  /** A candidate of another subject (hence another key) is refused before any policy comparison. */
  @Test
  void candidateOfAnotherSubjectIsRefusedBeforePolicyComparison() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("own", List.of(row("p_name", "玩家甲")));
    PreviewCacheReuseGuard guard =
        new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);

    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), "own");
    PreviewCacheComputation.Outcome outcome = chain.computation.complete(frame);
    PreviewCachePublication own = PreviewCachePublication.fromOutcome(TENANT, "own", outcome);

    chain.sourceRows("foreign", List.of(row("p_name", "别人的结果")));
    PreviewCachePublication foreign = chain.publish(TENANT, "foreign");

    // right frame, foreign candidate: refused on identity, no B prepare even runs
    AtomicInteger resolves = new AtomicInteger();
    doAnswer(call -> { resolves.incrementAndGet(); return chain.planned(PreviewCacheCoordinatorFixtures.resolvedForTest()); })
        .when(chain.routing).resolveForPlan(any());
    assertThatThrownBy(() -> guard.review(TENANT, "own", frame, foreign))
        .isInstanceOf(IllegalArgumentException.class);
    // also a wrong subject scope for the caller is refused up front
    assertThatThrownBy(() -> guard.review(TENANT, "someone-else", frame, own))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(resolves.get()).isZero(); // identity checks precede any recheck work
  }

  /** VIEW maskPattern change between A and B: S_B fails sameAs, fixed message, nothing output. */
  @Test
  void viewPolicyChangeBetweenAAndBRefusesTheCandidate() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("view-flip", List.of(row("p_name", "玩家甲")));
    PreviewCacheReuseGuard guard =
        new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);

    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), "view-flip");
    PreviewCachePublication publication =
        PreviewCachePublication.fromOutcome(TENANT, "view-flip", chain.computation.complete(frame));

    AtomicBoolean flip = new AtomicBoolean();
    doAnswer(call -> flip.get() ? new Decision(true, true, "FULL", "PII") : BASE)
        .when(chain.policies).decide(anyString(), anyString(), any());
    flip.set(true); // the policy flips after the leader computed, before B

    assertThatThrownBy(() -> guard.review(TENANT, "view-flip", frame, publication))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("字段策略发生变化");
  }

  /** SEARCH-only decision change for the requested field also fails the complete sameAs comparison. */
  @Test
  void searchOnlyPolicyChangeBetweenAAndBRefusesTheCandidate() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("search-flip", List.of(row("p_name", "玩家甲")));
    PreviewCacheReuseGuard guard =
        new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);

    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), "search-flip");
    PreviewCachePublication publication =
        PreviewCachePublication.fromOutcome(TENANT, "search-flip", chain.computation.complete(frame));

    AtomicBoolean flip = new AtomicBoolean();
    doAnswer(call -> {
      if (flip.get() && call.getArgument(2) == Action.SEARCH) {
        return new Decision(false, false, null, "SEARCH_REQUIRED");
      }
      return BASE;
    }).when(chain.policies).decide(anyString(), anyString(), any());
    flip.set(true);

    assertThatThrownBy(() -> guard.review(TENANT, "search-flip", frame, publication))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("字段策略发生变化");
  }

  /** A changed downstream version between A and B fails requireSame with the planner's real exception. */
  @Test
  void stampChangeBetweenAAndBRefusesTheCandidateWithTheRealCause() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("stamp-flip", List.of(row("p_name", "玩家甲")));
    PreviewCacheReuseGuard guard =
        new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);

    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), "stamp-flip");
    PreviewCachePublication publication =
        PreviewCachePublication.fromOutcome(TENANT, "stamp-flip", chain.computation.complete(frame));

    // B observes a genuinely different downstream version: route version bumped
    when(chain.routing.resolveForPlan(chain.scoped))
        .thenReturn(chain.planned(PreviewCacheCoordinatorFixtures.resolvedWithVersionsForTest(
            Map.of("dataset", 1L, "route", 99L, "binding", 3L, "connection", 4L))));

    assertThatThrownBy(() -> guard.review(TENANT, "stamp-flip", frame, publication))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("已变更");
  }

  /** An authorization denial in B propagates the original exception unchanged. */
  @Test
  void authorizationDenialInBPropagatesTheRealException() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("denied", List.of(row("p_name", "玩家甲")));
    PreviewCacheReuseGuard guard =
        new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);

    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), "denied");
    PreviewCachePublication publication =
        PreviewCachePublication.fromOutcome(TENANT, "denied", chain.computation.complete(frame));

    AccessDeniedException denial = new AccessDeniedException("复核期间授权被撤销");
    doAnswer(call -> { throw denial; }).when(chain.authorization).requireForPlan(anyLong(), any());

    assertThatThrownBy(() -> guard.review(TENANT, "denied", frame, publication)).isSameAs(denial);
  }

  /**
   * A schema change (field order swapped) with deliberately unchanged stamp and policy: the
   * complete sameAs still passes, but the key rebuilt from the B material no longer matches
   * the candidate's key, so the old result shape is never output.
   */
  @Test
  void schemaChangeWithUnchangedStampAndPolicyRefusesTheOldShape() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("schema", List.of(row("p_name", "玩家甲")));
    PreviewCacheReuseGuard guard =
        new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);

    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), "schema");
    PreviewCachePublication publication =
        PreviewCachePublication.fromOutcome(TENANT, "schema", chain.computation.complete(frame));

    // B sees the same fields in a different order: same stamp, same decisions, new schema digest
    when(chain.catalog.view(chain.domain)).thenReturn(PreviewCacheCoordinatorFixtures.datasetWithReorderedFieldsForTest());

    assertThatThrownBy(() -> guard.review(TENANT, "schema", frame, publication))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("结果模式");
  }

  /**
   * Waiter choreography: await the bound candidate, run one's own B (gated so the cancellation
   * demonstrably lands inside B), commit only after B — a cancellation during B refuses the
   * commit and produces no projection, while a second waiter still completes its own B,
   * commits and only then projects; every waiter seat is released in finally.
   */
  @Test
  void waiterRunsOwnBBeforeCommitAndProjectsOnlyAfterCommit() throws Exception {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("shared", List.of(row("p_name", "共享结果")));
    PreviewCacheReuseGuard guard =
        new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);
    PreviewCacheCoordinator coordinator =
        new PreviewCacheCoordinator(Settings.defaults(), new MutableClock(T0));

    // leader computation: resolves 1 (A) and 2 (F)
    PreviewCachePublication publication = chain.publish(TENANT, "shared");
    PreviewCacheKey key = key(TENANT, "shared");
    var leader = coordinator.registerOrJoin(TENANT, key);
    Registration w1 = coordinator.registerOrJoin(TENANT, key);
    Registration w2 = coordinator.registerOrJoin(TENANT, key);
    assertThat(coordinator.decideSuccess(leader.slot(), publication)).isTrue();

    // The doAnswer stub is registered after the leader's own A/F prepares, so from its point of
    // view waiter 1's own begin is call 1 and its frame-B recheck is call 2: the gate lands
    // demonstrably inside waiter 1's frame B.
    AtomicInteger resolves = new AtomicInteger();
    BlockingGate gateB = new BlockingGate();
    doAnswer(call -> {
      if (resolves.incrementAndGet() == 2) {
        gateB.await();
      }
      return chain.planned(PreviewCacheCoordinatorFixtures.resolvedForTest());
    }).when(chain.routing).resolveForPlan(any());

    AtomicReference<Throwable> w1Error = new AtomicReference<>();
    AtomicBoolean w1Projected = new AtomicBoolean();
    CountDownLatch w1Done = new CountDownLatch(1);
    Thread waiter1 = new Thread(() -> {
      try {
        PreviewCacheComputation.RequestFrame own = chain.computation.begin(42L, request(), "shared"); // recheck-view call 1
        var decision = coordinator.awaitDecision(leader.slot(), w1.token());
        assertThat(decision.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
        Reused reused = guard.review(TENANT, "shared", own, decision.publication()); // call 2: gated frame B
        if (coordinator.commitDelivery(leader.slot(), w1.token()) == CommitOutcome.COMMITTED) {
          w1Projected.set(reused.toResponse() != null); // projection only after COMMITTED
        }
      } catch (Throwable error) {
        w1Error.set(error);
      } finally {
        coordinator.releaseWaiter(leader.slot(), w1.token());
        w1Done.countDown();
      }
    }, "waiter-1");
    try {
      waiter1.start();
      gateB.awaitEntered(); // waiter 1 is inside its own frame B right now
      assertThat(coordinator.cancelWaiter(leader.slot(), w1.token())).isTrue(); // cancellation lands during B
      gateB.open();
      assertThat(w1Done.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      waiter1.join(10_000L);
      assertThat(w1Error.get()).isNull();
      assertThat(w1Projected.get()).isFalse(); // REJECTED_CANCELLED: zero projection, zero output

      // waiter 2: own begin (resolve 5), own B (resolve 6), commit, then project
      PreviewCacheComputation.RequestFrame own = chain.computation.begin(42L, request(), "shared");
      var decision = coordinator.awaitDecision(leader.slot(), w2.token());
      assertThat(decision.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
      Reused reused = guard.review(TENANT, "shared", own, decision.publication());
      assertThat(coordinator.commitDelivery(leader.slot(), w2.token())).isEqualTo(CommitOutcome.COMMITTED);
      var response = reused.toResponse(); // only now does the projection happen
      assertThat(response.rows()).isEqualTo(List.of(Map.of("name", "共享结果")));
      assertThat(response.elapsedMs()).isZero();
      assertThat(resolves.get()).isEqualTo(4); // w1 A,B + w2 A,B recheck-views: no shared global skip
      verify(chain.access, times(1)).read(anyLong(), any(), anyString()); // only the leader read the source
    } finally {
      gateB.open(); // never leave the gate closed on failure paths
      w1Done.await(10, java.util.concurrent.TimeUnit.SECONDS);
      waiter1.join(10_000L);
      coordinator.releaseWaiter(leader.slot(), w1.token());
      coordinator.releaseWaiter(leader.slot(), w2.token());
      coordinator.finallyRelease(leader.slot());
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** A real frame-B failure propagates its original cause and the waiter seat is released in finally. */
  @Test
  void waiterBFailurePropagatesTheOriginalCauseAndFinallyReleases() throws Exception {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("b-fail", List.of(row("p_name", "共享结果")));
    PreviewCacheReuseGuard guard =
        new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);
    PreviewCacheCoordinator coordinator =
        new PreviewCacheCoordinator(Settings.defaults(), new MutableClock(T0));

    PreviewCachePublication publication = chain.publish(TENANT, "b-fail");
    PreviewCacheKey key = key(TENANT, "b-fail");
    var leader = coordinator.registerOrJoin(TENANT, key);
    Registration w1 = coordinator.registerOrJoin(TENANT, key);
    assertThat(coordinator.decideSuccess(leader.slot(), publication)).isTrue();

    // The doAnswer stub is registered after the leader's prepares, so the waiter's own begin is
    // call 1 and its frame-B recheck is call 2: the real failure lands inside frame B.
    IllegalStateException cause = new IllegalStateException("连接中断");
    AtomicInteger resolves = new AtomicInteger();
    doAnswer(call -> {
      if (resolves.incrementAndGet() == 2) { // waiter's frame B
        throw cause;
      }
      return chain.planned(PreviewCacheCoordinatorFixtures.resolvedForTest());
    }).when(chain.routing).resolveForPlan(any());

    AtomicReference<Throwable> w1Error = new AtomicReference<>();
    CountDownLatch w1Done = new CountDownLatch(1);
    Thread waiter = new Thread(() -> {
      try {
        PreviewCacheComputation.RequestFrame own = chain.computation.begin(42L, request(), "b-fail");
        var decision = coordinator.awaitDecision(leader.slot(), w1.token());
        assertThat(decision.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
        guard.review(TENANT, "b-fail", own, decision.publication()); // B fails with the real cause
      } catch (Throwable error) {
        w1Error.set(error);
      } finally {
        coordinator.releaseWaiter(leader.slot(), w1.token());
        w1Done.countDown();
      }
    }, "waiter-b-fail");
    try {
      waiter.start();
      assertThat(w1Done.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      waiter.join(10_000L);
      assertThat(w1Error.get()).isSameAs(cause); // original cause, never rewritten or swallowed
      assertThat(leader.slot().waiterCount()).isZero(); // the seat was released in finally
      assertThat(w1.token().phase()).isEqualTo(PreviewCacheCoordinator.LocalPhase.WAITING); // never committed
    } finally {
      w1Done.await(10, java.util.concurrent.TimeUnit.SECONDS);
      waiter.join(10_000L);
      coordinator.releaseWaiter(leader.slot(), w1.token());
      coordinator.finallyRelease(leader.slot());
    }
  }

  private static Map<String, Object> row(String key, Object value) {
    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
    row.put(key, value);
    return row;
  }
}
