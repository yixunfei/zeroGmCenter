package com.gmweb.service;

import static com.gmweb.service.LegacyApprovalCommitHooksTest.*;
import static com.gmweb.service.LegacyApprovalT1Coordinator.Status.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import com.gmweb.approvaltarget.owner.ConfigLocalReadFixture;
import com.gmweb.repo.LegacyApprovalObservationStore;
import com.gmweb.repo.LegacyExportApprovalReadStore;
import com.gmweb.service.LegacyApprovalRecipientReader.AuthorizedReference;
import com.gmweb.service.LegacyApprovalRecipientReader.RoutePreparation;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

class LegacyApprovalT1CoordinatorTest {
  private final LegacyApprovalCommitHooksTest fixture = new LegacyApprovalCommitHooksTest();
  private static final String INCARNATION = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";

  @BeforeAll static void setup() throws Exception { LegacyApprovalCommitHooksTest.setup(); }
  @AfterAll static void close() throws Exception { LegacyApprovalCommitHooksTest.close(); }
  @BeforeEach void clear() { fixture.clear(); }
  @AfterEach void clean() { LegacyApprovalEventSourceTest.t1Probe = null; fixture.contextClean(); }

  static LegacyApprovalEventObserver observerProxy() {
    return proxy(new LegacyApprovalEventObserver(proxy(new LegacyApprovalObservationReader(
        new LegacyExportApprovalReadStore(jdbc, factory), new LegacyApprovalObservationStore(jdbc)))));
  }

  @SuppressWarnings("unchecked")
  private static <T> T proxy(T target) {
    var proxy = new ProxyFactory(target);
    proxy.setProxyTargetClass(true);
    if (target instanceof LegacyApprovalObservationReader)
      proxy.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
        try { return invocation.proceed(); }
        catch (RuntimeException failure) { throw new AssertionError("test observation read failed", failure); }
      });
    proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(ds),
        new AnnotationTransactionAttributeSource()));
    return (T) proxy.getProxy();
  }

  enum Scenario {
    READY, ANCHOR, CONDITION, DISABLED_ROUTE, NO_ROUTE, NO_RECIPIENT, INVALID_ROUTE, IDENTITY_OR_CLEANUP,
    DIFFERENT_REFERENCE, SWAPPED, CROSS_READ, CHANGED_TUPLE, CHANGED_SOURCE, OBSERVER_SOURCE,
    DEFAULT_CONFIG, DEFAULT_OWNER, DISABLED_CONFIG, INVALID_CONFIG, PARTIAL_FIRST, PARTIAL_LAST,
    OWNER_FAILURE, CONFIG_FINISH_FAILURE
  }

  @ParameterizedTest @EnumSource(Scenario.class)
  void committedSourceProducesOnlyTheExpectedBatch(Scenario scenario) {
    long tenant = switch (scenario) {
      case DISABLED_CONFIG -> 43;
      case INVALID_CONFIG -> 44;
      default -> 42;
    };
    var child = fixture.child("RUNNING", "APPROVED");
    var run = fixture.run("UNKNOWN", child.getId());
    jdbc.update("UPDATE export_jobs SET tenant_id=? WHERE id=?", tenant, child.getId());
    jdbc.update("UPDATE scheduled_job_runs SET tenant_id=? WHERE id=?", tenant, run.getId());
    jdbc.update("UPDATE scheduled_jobs SET tenant_id=? WHERE id=?", tenant, run.getJobId());
    if (scenario == Scenario.ANCHOR)
      jdbc.update("UPDATE scheduled_job_runs SET tenant_id=1 WHERE id=?", run.getId());
    if (scenario == Scenario.CONDITION)
      jdbc.update("UPDATE scheduled_job_runs SET status='SUBMITTED' WHERE id=?", run.getId());

    var realObserver = observerProxy();
    var observer = mock(LegacyApprovalEventObserver.class);
    when(observer.observe(any(LegacyApprovalHint.class))).thenAnswer(invocation -> {
      var observed = realObserver.observe(invocation.<LegacyApprovalHint>getArgument(0));
      return scenario == Scenario.OBSERVER_SOURCE
          ? LegacyApprovalObservationResult.observed(advanced(observed.observation(), Scenario.CHANGED_SOURCE), null, null)
          : observed;
    });

    var resolver = mock(LegacyApprovalRecipientResolver.class);
    when(resolver.prepareRoute(any())).thenAnswer(invocation -> {
      LegacyApprovalObservationResult observed = invocation.getArgument(0);
      var o = observed.observation();
      assertThat(o.tenantId()).isEqualTo(tenant);
      assertThat(o.jobId()).isEqualTo(run.getJobId());
      assertThat(o.runId()).isEqualTo(run.getId());
      assertThat(o.exportId()).isEqualTo(child.getId());
      assertThat(o.eventKind()).isEqualTo(LegacyApprovalEvent.Kind.LATE_CHILD_TERMINAL);
      assertThat(o.source()).isEqualTo(LegacyApprovalObservation.Source.COMMITTED_HINT);
      assertThat(o.committedOutcome()).isEqualTo(LegacyApprovalHint.Outcome.FAILED);
      return route(advanced(o, scenario), scenario);
    });

    try (var reads = new ConfigLocalReadFixture(false, true)) {
      if (scenario == Scenario.OWNER_FAILURE) reads.failThirdOwnerCaptureWithError();
      if (scenario == Scenario.CONFIG_FINISH_FAILURE) reads.expireConfig();
      var config = spy(switch (scenario) {
        case DEFAULT_CONFIG -> new ApprovalConfigLocalReader();
        case DEFAULT_OWNER -> new ApprovalConfigLocalReader(reads.gate(), new ApprovalOwnerLocalReads());
        case PARTIAL_FIRST, PARTIAL_LAST -> new ApprovalConfigLocalReader(reads.gate(), reads.bridge(false));
        default -> new ApprovalConfigLocalReader(reads.gate(), reads.bridge(true));
      });
      var coordinator = new LegacyApprovalT1Coordinator(observer, resolver, config);
      var result = new AtomicReference<LegacyApprovalT1Coordinator.Result>();
      LegacyApprovalEventSourceTest.t1Probe = permit -> {
        assertThat(result.getAndSet(coordinator.prepare(permit))).isNull();
        assertThat(coordinator.prepare(permit).status()).isEqualTo(PREPARE_FAILED);
      };
      fixture.transaction().executeWithoutResult(status -> {
        assertThat(failure.markFailed(tenant, child.getId(), "controlled")).isOne();
        assertThat(result.get()).isNull();
      });
      assertThat(result.get()).isNotNull();
      var expected = expected(scenario);
      assertThat(result.get().status()).isEqualTo(expected);
      verify(observer).observe(any(LegacyApprovalHint.class));
      if (scenario == Scenario.ANCHOR || scenario == Scenario.CONDITION || scenario == Scenario.OBSERVER_SOURCE)
        verifyNoInteractions(resolver);
      else verify(resolver).prepareRoute(any());
      if (needsConfig(scenario)) verify(config).read(eq(tenant), anyList());
      else {
        verifyNoInteractions(config);
        assertThat(reads.configFinishes()).isZero();
        assertThat(reads.ownerCaptures()).isZero();
      }
      if (expected == READY) verifyPlan(result.get().plan(), run.getId(), child.getId());
      else assertThat(result.get().plan()).isNull();
      if (scenario == Scenario.DISABLED_CONFIG) {
        assertThat(reads.configFinishes()).isOne();
        assertThat(reads.ownerCaptures()).isZero();
      }
      if (scenario == Scenario.PARTIAL_FIRST || scenario == Scenario.PARTIAL_LAST) {
        assertThat(reads.ownerCaptures()).isEqualTo(2);
        assertThat(reads.configFinishes()).isOne();
      }
      if (scenario == Scenario.OWNER_FAILURE || scenario == Scenario.CONFIG_FINISH_FAILURE) {
        reads.assertOwnerQuotaAvailable();
        if (scenario == Scenario.CONFIG_FINISH_FAILURE) reads.republishConfig();
        reads.assertConfigQuotaAvailable(tenant);
      }
    }
  }

  private static LegacyApprovalT1Coordinator.Status expected(Scenario s) {
    return switch (s) {
      case READY -> READY;
      case ANCHOR -> ANCHOR_INVALID;
      case CONDITION -> PRECONDITION_NOT_MET;
      case DISABLED_ROUTE, DISABLED_CONFIG -> DISABLED;
      case NO_ROUTE -> NO_ROUTE;
      case NO_RECIPIENT -> NO_RECIPIENT;
      case INVALID_ROUTE, INVALID_CONFIG -> ROUTE_INVALID;
      default -> PREPARE_FAILED;
    };
  }

  private static boolean needsConfig(Scenario s) {
    return switch (s) {
      case READY, DEFAULT_CONFIG, DEFAULT_OWNER, DISABLED_CONFIG, INVALID_CONFIG,
          PARTIAL_FIRST, PARTIAL_LAST, OWNER_FAILURE, CONFIG_FINISH_FAILURE -> true;
      default -> false;
    };
  }

  private static LegacyApprovalObservation advanced(LegacyApprovalObservation o, Scenario s) {
    var source = s == Scenario.CHANGED_SOURCE ? LegacyApprovalObservation.Source.RECOVERY_CURRENT : o.source();
    return new LegacyApprovalObservation(o.tenantId(), o.jobId(), o.runId() + (s == Scenario.CHANGED_TUPLE ? 1 : 0),
        o.exportId(), o.eventKind(), s == Scenario.CHANGED_SOURCE ? null : o.committedOutcome(), source,
        o.parentStatus(), LegacyApprovalEvent.Child.SUCCEEDED, o.approvalState(), Instant.now(), o.manualRequired(), o.entry());
  }

  private static RoutePreparation route(LegacyApprovalObservation o, Scenario s) throws Exception {
    var status = switch (s) {
      case DISABLED_ROUTE -> LegacyApprovalRecipients.Status.DISABLED;
      case NO_ROUTE -> LegacyApprovalRecipients.Status.NO_ROUTE;
      case NO_RECIPIENT -> LegacyApprovalRecipients.Status.NO_RECIPIENT;
      case INVALID_ROUTE -> LegacyApprovalRecipients.Status.ROUTE_INVALID;
      case IDENTITY_OR_CLEANUP -> LegacyApprovalRecipients.Status.PREPARE_FAILED;
      default -> LegacyApprovalRecipients.Status.ELIGIBLE;
    };
    if (s == Scenario.IDENTITY_OR_CLEANUP) return RoutePreparation.closed(status);
    long tenant = o.tenantId();
    var a = reference(tenant, 8, "target-" + tenant + "-8");
    var b = reference(tenant, 7, s == Scenario.PARTIAL_FIRST || s == Scenario.PARTIAL_LAST ? "missing" : "target-" + tenant + "-7");
    var refs = status != LegacyApprovalRecipients.Status.ELIGIBLE ? List.<Reference>of()
        : s == Scenario.PARTIAL_LAST ? List.of(a, b) : List.of(b, a);
    var version = "a".repeat(64);
    var snapshot = new UnauthorisedApprovalRoute.Snapshot(tenant, "rev", version, true, true,
        UnauthorisedApprovalRoute.Status.CANDIDATES, UnauthorisedApprovalRoute.Error.NONE, List.of(a.binding(), b.binding()));
    var recipients = new LegacyApprovalRecipients(status, o, "rev", version, true, true, refs);
    List<AuthorizedReference> authorized = refs.isEmpty() ? List.of() : switch (s) {
      case DIFFERENT_REFERENCE -> List.of(authorized(cloneReference(b)), authorized(a));
      case SWAPPED -> List.of(authorized(a), authorized(b));
      case CROSS_READ -> List.of(authorized(cloneReference(b)), authorized(cloneReference(a)));
      default -> List.of(authorized(refs.get(0)), authorized(refs.get(1)));
    };
    // Only the component fixture bypasses reader construction so it can inject malformed pairings.
    var constructor = RoutePreparation.class.getDeclaredConstructor(UnauthorisedApprovalRoute.Snapshot.class,
        LegacyApprovalRecipients.class, List.class);
    constructor.setAccessible(true);
    return constructor.newInstance(snapshot, recipients, authorized);
  }

  private static AuthorizedReference authorized(Reference reference) throws Exception {
    var constructor = AuthorizedReference.class.getDeclaredConstructor(Reference.class, long.class, long.class, String.class);
    constructor.setAccessible(true);
    return constructor.newInstance(reference, reference.tenantId(), reference.userId(), INCARNATION);
  }

  private static Reference reference(long tenant, long user, String target) {
    return new Reference(tenant, user, new UnauthorisedApprovalRoute.Binding(tenant, user, target,
        UnauthorisedApprovalRoute.Channel.PRIVATE_WEBHOOK), Set.of(LegacyApprovalRecipients.Group.OPERATIONS),
        LegacyApprovalEvent.Entry.RUN_APPROVAL);
  }

  private static Reference cloneReference(Reference ref) {
    return new Reference(ref.tenantId(), ref.userId(), ref.binding(), ref.groups(), ref.entry());
  }

  private static void verifyPlan(LegacyApprovalT1Plan plan, long run, long child) {
    assertThat(plan.observation().runId()).isEqualTo(run);
    assertThat(plan.observation().exportId()).isEqualTo(child);
    assertThat(plan.observation().childStatus()).isEqualTo(LegacyApprovalEvent.Child.SUCCEEDED);
    assertThat(plan.targets()).extracting(t -> t.reference().userId()).containsExactly(7L, 8L);
    assertThat(plan.route().bindings()).extracting(UnauthorisedApprovalRoute.Binding::userId).containsExactly(8L, 7L);
    assertThat(plan.config().candidates()).hasSize(2);
    assertThat(plan.config().tombstones()).containsExactly("deleted");
    assertThat(plan.sources()).containsOnlyKeys(Kind.CONFIG, Kind.OWNERSHIP, Kind.NETWORK, Kind.SECRET);
    for (var target : plan.targets()) {
      long user = target.reference().userId();
      var suffix = "42-" + user;
      var host = "host" + suffix + ".example.invalid";
      assertThat(target.candidate()).isEqualTo(new UnverifiedApprovalTarget.Candidate(42, user, "target-" + suffix,
          "PRIVATE_WEBHOOK", "https://" + host + "/hook?x=1", host, 443, "BEARER", "BEARER_V1",
          "secret-" + suffix, "s1", "proof-" + suffix, "p1", "network-" + suffix, "n1"));
      assertThat(target.businessIncarnation()).isEqualTo(INCARNATION);
      assertThat(target.ownership().identityIncarnation()).isEqualTo("identity-" + user);
      assertThat(target.ownership().stableRecipientId()).isEqualTo("recipient-" + user);
      assertThat(target.network().approvedCidrs()).containsExactly(new LegacyApprovalT1Plan.Prefix("0a000000", 8));
      assertThat(target.network().table().prefixes()).hasSize(1);
      assertThat(target.network().digest()).isEqualTo("01");
      assertThat(target.secret().matchesExpectedVersion(target.secretRequest())).isTrue();
      assertThatThrownBy(() -> target.network().table().prefixes().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
    assertThatThrownBy(() -> plan.targets().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> plan.sources().clear()).isInstanceOf(UnsupportedOperationException.class);
  }
}
