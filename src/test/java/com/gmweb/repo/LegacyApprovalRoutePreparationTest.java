package com.gmweb.repo;

import static com.gmweb.repo.LegacyApprovalRecipientsH2Test.*;
import static com.gmweb.service.LegacyApprovalRecipients.Group.*;
import static com.gmweb.service.LegacyApprovalRecipients.Status.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

import com.gmweb.security.TenantContext;
import com.gmweb.service.*;
import com.gmweb.service.LegacyApprovalEvent.Entry;
import com.gmweb.service.LegacyApprovalRecipientReader.RoutePreparation;
import com.gmweb.service.UnauthorisedApprovalRoute.Binding;
import com.gmweb.service.UnauthorisedApprovalRoute.Error;
import com.gmweb.service.UnauthorisedApprovalRoute.Snapshot;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.*;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.AopUtils;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class LegacyApprovalRoutePreparationTest {
  static LegacyApprovalRecipientsFixture f;
  static final AtomicReference<UnaryOperator<Snapshot>> afterCapture = new AtomicReference<>();
  static final AtomicReference<Snapshot> lastCapture = new AtomicReference<>();
  static final AtomicReference<Runnable> beforeReader = new AtomicReference<>();

  @BeforeAll static void open() throws Exception {
    var registry = spy(new TenantApprovalRouteRegistry(""));
    // The real current() captures the real registry state first; the one-shot hook then publishes
    // another real input or supplies an impossible snapshot for defensive provenance checks.
    doAnswer(call -> {
      Snapshot captured = (Snapshot) call.callRealMethod();
      var action = afterCapture.getAndSet(null);
      Snapshot returned = action == null ? captured : action.apply(captured);
      lastCapture.set(returned);
      return returned;
    }).when(registry).current(anyLong());
    f = new LegacyApprovalRecipientsFixture(false, registry);
    var reader = (Advised) f.context.getBean(LegacyApprovalRecipientReader.class);
    reader.addAdvice(0, (MethodInterceptor) call -> {
      if (call.getMethod().getName().startsWith("prepareRoute")) {
        var action = beforeReader.getAndSet(null);
        if (action != null) action.run();
      }
      return call.proceed();
    });
  }
  @AfterAll static void close() { if (f != null) f.close(); }
  @BeforeEach void reset() {
    afterCapture.set(null); lastCapture.set(null); beforeReader.set(null); f.reset();
    TenantContext.set(88L); TenantContext.setGame(11L); TenantContext.setEnvironment(12L);
    TenantContext.setZone(13L); TenantContext.setTrace("caller-trace"); TenantContext.setActor("caller-actor");
    var auth = new UsernamePasswordAuthenticationToken("stale-caller", null,
        List.of(new SimpleGrantedAuthority("export:approve")));
    auth.setDetails(88L); SecurityContextHolder.getContext().setAuthentication(auth);
  }
  @AfterEach void clear() {
    afterCapture.set(null); beforeReader.set(null); TenantContext.clear(); SecurityContextHolder.clearContext();
  }

  @Test void eligibleUsesTheSameCaptureAndImmutableAuthorisedReferences() {
    var observed = observePending(f);
    f.configure(f.owner, f.approver, f.foreign);
    Snapshot before = f.routes.current(41);
    var result = check(observed);
    assertThat(result.status()).isEqualTo(ELIGIBLE);
    assertThat(result.routeSnapshot()).isSameAs(lastCapture.get()).isEqualTo(before);
    assertThat(result.routeSnapshot().revision()).isEqualTo(result.recipients().revision()).isNotBlank();
    assertThat(result.routeSnapshot().contentVersion()).isEqualTo(result.recipients().contentVersion()).isNotBlank();
    assertThat(result.routeSnapshot().error()).isEqualTo(Error.NONE);
    assertThat(result.routeSnapshot().globalEnabled()).isTrue();
    assertThat(result.routeSnapshot().tenantEnabled()).isTrue();
    assertThat(ids(result.recipients())).containsExactlyInAnyOrder(f.owner, f.approver).doesNotContain(f.foreign);
    assertReference(result.recipients(), f.owner, Set.of(REQUESTER, APPROVER), Entry.ITEM);
    var ref = result.recipients().references().get(0);
    assertThat(result.routeSnapshot().bindings()).anySatisfy(b -> assertThat(ref.binding()).isSameAs(b));
    assertThatThrownBy(() -> result.routeSnapshot().bindings().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> result.recipients().references().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> ref.groups().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThat(result.toString()).isEqualTo("LegacyApprovalRoutePreparation")
        .doesNotContain("owner", "internal-", result.routeSnapshot().contentVersion());
  }

  @Test void disabledNoRouteAndNoRecipientAreDistinct() {
    var observed = observePending(f);
    load("legacyApprovalEvents: {enabled: false}");
    assertStatus(observed, DISABLED, Error.NONE);
    load("legacyApprovalEvents: {enabled: true, tenants: {'41': {enabled: false, revision: d"
        + (++f.revision) + ", users: {}}}}");
    assertStatus(observed, DISABLED, Error.NONE);
    load("legacyApprovalEvents: {enabled: true}");
    assertStatus(observed, NO_ROUTE, Error.NONE);
    f.configure();
    assertStatus(observed, NO_ROUTE, Error.NONE);
    f.configure(f.other);
    assertStatus(observed, NO_RECIPIENT, Error.NONE);
  }

  @Test void malformedInputAndIoFailureHaveDifferentOriginsAndNoStaleReferences() {
    var observed = observePending(f);
    f.configure(f.approver);
    assertThat(check(observed).status()).isEqualTo(ELIGIBLE);
    load("legacyApprovalEvents: [invalid]");
    var malformed = check(observed);
    assertThat(malformed.status()).isEqualTo(ROUTE_INVALID);
    assertThat(malformed.routeSnapshot().error()).isEqualTo(Error.TOP_LEVEL_INVALID);
    assertThat(malformed.routeSnapshot().bindings()).isEmpty();
    assertThat(malformed.recipients().references()).isEmpty();
    f.configure(f.approver);
    Snapshot valid = f.routes.current(41);
    load("legacyApprovalEvents: {enabled: true, tenants: {'41': {enabled: true, revision: "
        + valid.revision() + ", users: {'" + f.approver + "': {targetRef: changed, channel: PRIVATE_IM}}}}}");
    assertStatus(observed, ROUTE_INVALID, Error.REVISION_REUSED);
    load("x".repeat(1_048_577));
    assertStatus(observed, ROUTE_INVALID, Error.INPUT_BUDGET);
    f.configure(f.approver);
    failLoad();
    var failed = check(observed);
    assertThat(failed.status()).isEqualTo(PREPARE_FAILED);
    assertThat(failed.routeSnapshot()).isSameAs(lastCapture.get());
    assertThat(failed.routeSnapshot().error()).isEqualTo(Error.LOAD_FAILED);
    assertThat(failed.routeSnapshot().bindings()).isEmpty();
    assertThat(failed.recipients().references()).isEmpty();
    assertThat(failed.toString()).doesNotContain("private-io-detail", "internal-");
    // Existing callers keep the established public result, including its coarse classification.
    assertThat(f.resolver.resolve(observed).status()).isEqualTo(ROUTE_INVALID);
  }

  @Test void unknownOriginAndTenantOrBindingMismatchFailClosed() {
    var observed = observePending(f);
    f.configure(f.approver);
    afterCapture.set(s -> new Snapshot(s.tenantId(), null, null, false, false,
        UnauthorisedApprovalRoute.Status.ROUTE_INVALID, Error.NONE, List.of()));
    assertClosedUnknown(check(observed));
    afterCapture.set(s -> new Snapshot(s.tenantId(), null, null, true, false,
        UnauthorisedApprovalRoute.Status.DISABLED, Error.NONE, List.of()));
    assertClosedUnknown(check(observed));
    afterCapture.set(s -> new Snapshot(s.tenantId() + 1, s.revision(), s.contentVersion(), true, true,
        s.status(), s.error(), s.bindings()));
    assertClosedUnknown(check(observed));
    afterCapture.set(s -> new Snapshot(s.tenantId(), s.revision(), s.contentVersion(), true, true,
        s.status(), s.error(), List.of(new Binding(42, f.approver, "private-ref", s.bindings().get(0).channel()))));
    assertClosedUnknown(check(observed));
  }

  @Test void anchorsPreconditionsAndInfrastructureExceptionsStayDistinct() {
    var observed = observePending(f);
    var o = observed.observation();
    var forged = new LegacyApprovalObservation(o.tenantId() + 1, o.jobId(), o.runId(), o.exportId(), o.eventKind(),
        o.committedOutcome(), o.source(), o.parentStatus(), o.childStatus(), o.approvalState(),
        o.observedAt(), o.manualRequired(), o.entry());
    var mismatch = new LegacyApprovalObservationResult(forged, observed.definitionContext(), null);
    assertThat(check(mismatch).status()).isEqualTo(ANCHOR_INVALID);
    assertThat(check(new LegacyApprovalObservationResult(null, null,
        LegacyApprovalObservationResult.Skip.PRECONDITION_NOT_MET)).status()).isEqualTo(PRECONDITION_NOT_MET);
    f.business.childState("RUNNING", "APPROVED");
    assertThat(check(observed).status()).isEqualTo(PRECONDITION_NOT_MET);
    f.business.childState("PENDING_APPROVAL", "PENDING");
    f.business.fail.set(true);
    var failed = check(observed);
    assertClosedUnknown(failed);
    f.business.fail.set(false);
    f.configure(f.approver);
    f.beforeAuthorization = () -> { throw new IllegalStateException("private-authorisation-detail"); };
    var authorizationFailure = check(observed);
    assertThat(authorizationFailure.status()).isEqualTo(PREPARE_FAILED);
    assertThat(authorizationFailure.routeSnapshot()).isSameAs(lastCapture.get());
    assertThat(authorizationFailure.routeSnapshot().error()).isEqualTo(Error.NONE);
    assertThat(authorizationFailure.recipients().references()).isEmpty();
    assertThat(authorizationFailure.toString()).doesNotContain("private-authorisation-detail");
    f.beforeAuthorization = null;
  }

  @Test void publishedUpdatesNeverSpliceCapturedRouteAndAuthorisation() {
    var observed = observePending(f);
    f.configure(f.approver);
    Snapshot a = f.routes.current(41);
    afterCapture.set(s -> { f.configure(f.other); return s; });
    var old = check(observed);
    assertThat(old.routeSnapshot()).isEqualTo(a).isSameAs(lastCapture.get());
    assertThat(ids(old.recipients())).containsExactly(f.approver);
    var next = check(observed);
    assertThat(next.status()).isEqualTo(NO_RECIPIENT);
    assertThat(next.routeSnapshot().revision()).isNotEqualTo(a.revision());
    assertThat(next.routeSnapshot().contentVersion()).isNotEqualTo(a.contentVersion());
    assertThat(next.routeSnapshot().bindings().get(0).userId()).isEqualTo(f.other);

    f.configure(f.approver);
    Snapshot beforeFailure = f.routes.current(41);
    afterCapture.set(s -> { failLoad(); return s; });
    var stillEligible = check(observed);
    assertThat(stillEligible.routeSnapshot()).isEqualTo(beforeFailure);
    assertThat(ids(stillEligible.recipients())).containsExactly(f.approver);
    assertThat(check(observed).routeSnapshot().error()).isEqualTo(Error.LOAD_FAILED);

    afterCapture.set(s -> { f.configure(f.owner); return s; });
    var stillFailed = check(observed);
    assertThat(stillFailed.status()).isEqualTo(PREPARE_FAILED);
    assertThat(stillFailed.routeSnapshot().error()).isEqualTo(Error.LOAD_FAILED);
    assertThat(stillFailed.routeSnapshot().bindings()).isEmpty();
    assertThat(stillFailed.recipients().references()).isEmpty();
    var recovered = check(observed);
    assertThat(recovered.status()).isEqualTo(ELIGIBLE);
    assertThat(ids(recovered.recipients())).containsExactly(f.owner);
  }

  @Test void proxiedBoundariesAndRealRevocationRestoreCallerContext() throws Exception {
    assertThat(AopUtils.isAopProxy(f.resolver)).isTrue();
    assertThat(AopUtils.isAopProxy(f.context.getBean(LegacyApprovalRecipientReader.class))).isTrue();
    var observed = observePending(f);
    var outer = new TransactionTemplate(f.tx);
    outer.executeWithoutResult(status -> {
      Object outerResource = TransactionSynchronizationManager.getResource(f.factory);
      assertThat(outerResource).isNotNull();
      beforeReader.set(() -> {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(TransactionSynchronizationManager.getResource(f.factory)).isNull();
        assertThat(TenantContext.snapshot().tenantId()).isEqualTo(41L);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
      });
      afterCapture.set(s -> {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
        assertThat(TransactionSynchronizationManager.getResource(f.factory)).isNotSameAs(outerResource);
        return s;
      });
      assertThat(check(observed).status()).isEqualTo(ELIGIBLE);
      assertThat(beforeReader.get()).isNull();
      assertThat(TransactionSynchronizationManager.getResource(f.factory)).isSameAs(outerResource);
    });
    realRevocation(f, value -> check(value).recipients());
  }

  private static RoutePreparation check(LegacyApprovalObservationResult observed) {
    var state = f.business.snapshot(); var tenant = TenantContext.snapshot();
    var security = SecurityContextHolder.getContext(); var auth = security.getAuthentication();
    var result = f.resolver.prepareRoute(observed);
    assertThat(f.business.snapshot()).isEqualTo(state);
    assertThat(TenantContext.snapshot()).isEqualTo(tenant);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(auth);
    return result;
  }
  private static void assertStatus(LegacyApprovalObservationResult observed,
      LegacyApprovalRecipients.Status status, Error error) {
    var result = check(observed);
    assertThat(result.status()).isEqualTo(status);
    assertThat(result.routeSnapshot().error()).isEqualTo(error);
    assertThat(result.recipients().references()).isEmpty();
  }
  private static void assertClosedUnknown(RoutePreparation result) {
    assertThat(result.status()).isEqualTo(PREPARE_FAILED);
    assertThat(result.routeSnapshot()).isNull();
    assertThat(result.recipients().references()).isEmpty();
  }
  private static void load(String yaml) {
    f.routes.replace(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
  }
  private static void failLoad() {
    f.routes.replace(new InputStream() {
      @Override public int read() throws IOException { throw new IOException("private-io-detail"); }
    });
  }
}
