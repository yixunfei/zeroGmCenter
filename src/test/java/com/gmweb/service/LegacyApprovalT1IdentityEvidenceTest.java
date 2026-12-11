package com.gmweb.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.gmweb.approvaltarget.owner.ConfigLocalReadFixture;
import com.gmweb.repo.LegacyApprovalObservationStore;
import com.gmweb.repo.LegacyExportApprovalReadStore;
import com.gmweb.repo.LegacyExportArtifactSql;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.security.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import java.sql.Connection;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.hibernate.resource.jdbc.internal.AbstractLogicalConnectionImplementor;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.InvalidIsolationLevelException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class LegacyApprovalT1IdentityEvidenceTest {
  private static final long TENANT = 1;
  private static final long CHILD = 912;
  private static final Logger CONNECTION_LOGGER =
      (Logger) LoggerFactory.getLogger(AbstractLogicalConnectionImplementor.class);

  @Test void committedSourceHonorsRealIdentityAndReaderCleanup() throws Exception {
    try (var f = new IdentityReadFixture(false); var reads = new ConfigLocalReadFixture(TENANT)) {
      f.seed(940, TENANT);
      f.seed(941, TENANT);
      f.assign(TENANT, 940);
      f.assign(TENANT, 941);
      f.configure(940, 941);
      f.execute("INSERT INTO export_jobs(id,tenant_id,query_key,status,approval_state) "
          + "VALUES(912,1,'t1-identity','RUNNING','APPROVED')");
      f.execute("UPDATE scheduled_job_runs SET related_entity_type='EXPORT', related_entity_id=912 WHERE id=911");
      f.execute("GRANT UPDATE ON export_jobs TO " + f.runtime);

      var observer = f.context.getBean(LegacyApprovalEventObserver.class);
      var bridge = spy(reads.bridge(true));
      var config = spy(new ApprovalConfigLocalReader(reads.gate(), bridge));
      doAnswer(call -> {
        assertOutsideTransactions();
        assertFalse(CONNECTION_LOGGER.isDebugEnabled(), "recipient diagnostic scope must have exited");
        List<LegacyApprovalRecipients.Reference> refs = call.getArgument(1);
        assertEquals(List.of(940L, 941L), refs.stream().map(LegacyApprovalRecipients.Reference::userId).toList());
        return call.callRealMethod();
      }).when(config).read(eq(TENANT), anyList());

      var result = new AtomicReference<LegacyApprovalT1Coordinator.Result>();
      var coordinator = new LegacyApprovalT1Coordinator(observer, f.resolver, config);
      var writer = wireSource(f, coordinator, result);
      assertTrue(AopUtils.isAopProxy(observer));
      assertTrue(AopUtils.isAopProxy(f.context.getBean(LegacyApprovalObservationReader.class)));
      assertTrue(AopUtils.isAopProxy(f.resolver));
      assertTrue(AopUtils.isAopProxy(f.context.getBean(LegacyApprovalRecipientReader.class)));
      assertTrue(AopUtils.isAopProxy(f.context.getBean(LegacyApprovalSourceBoundary.class)));
      assertTrue(AopUtils.isAopProxy(writer));

      assertCommit(f, writer, result, LegacyApprovalT1Coordinator.Status.DISABLED);
      verify(config).read(eq(TENANT), anyList());
      assertEquals(1, reads.configFinishes());
      reads.assertConfigQuotaAvailable(TENANT);
      clearInvocations(config);

      var output = new ListAppender<ILoggingEvent>();
      output.start();
      CONNECTION_LOGGER.addAppender(output);
      try {
        f.beforeIdentity = () -> f.source.failAutoCommitReset.set(true);
        assertCommit(f, writer, result, LegacyApprovalT1Coordinator.Status.PREPARE_FAILED);
        assertFalse(f.source.failAutoCommitReset.get(), "reader connection threw on setAutoCommit(true) after commit");
        assertTrue(output.list.isEmpty(), "diagnostic scope must suppress the Hibernate reset report");
      } finally {
        f.beforeIdentity = null;
        CONNECTION_LOGGER.detachAppender(output);
        output.stop();
      }
      verifyNoInteractions(config);

      f.execute("DELETE FROM business_user_identity WHERE user_id=941");
      assertCommit(f, writer, result, LegacyApprovalT1Coordinator.Status.PREPARE_FAILED);
      verifyNoInteractions(config, bridge);
      assertEquals(1, reads.configFinishes());
      assertEquals(0, reads.ownerCaptures());
    }
  }

  private static LegacyExportFailureService wireSource(IdentityReadFixture f,
      LegacyApprovalT1Coordinator coordinator, AtomicReference<LegacyApprovalT1Coordinator.Result> result) {
    var context = f.context;
    context.registerBean(LegacyApprovalSourceBoundary.class, () -> new LegacyApprovalSourceBoundary(coordinator) {
      @Override public void accept(LegacyApprovalSourcePermit permit) {
        assertOutsideTransactions();
        assertNull(result.getAndSet(coordinator.prepare(permit)));
      }
    });
    context.registerBean(LegacyApprovalSourceDispatcher.class);
    context.registerBean(LegacyApprovalHintReceiver.class);
    context.registerBean(LegacyApprovalHookDiagnostics.class);
    context.registerBean(LegacyApprovalCommitHooks.class);
    context.registerBean(LegacyExportFailureService.class, () -> new LegacyExportFailureService(
        new LegacyExportArtifactSql(f.jdbc, context.getBean(EntityManagerFactory.class)),
        context.getBean(LegacyApprovalCommitHooks.class)));
    return context.getBean(LegacyExportFailureService.class);
  }

  private static void assertCommit(IdentityReadFixture f, LegacyExportFailureService writer,
      AtomicReference<LegacyApprovalT1Coordinator.Result> result, LegacyApprovalT1Coordinator.Status expected)
      throws Exception {
    f.execute("UPDATE export_jobs SET status='RUNNING' WHERE id=912");
    result.set(null);
    int identityReads = f.identityReads.get();
    int queries = f.source.identityQueries.get();
    try (var caller = new BackgroundExecutionContext(2L, 3L, 4L, "t1-caller")) {
      TenantContext.setZone(5L);
      TenantContext.setTrace("t1-trace");
      var snapshot = TenantContext.snapshot();
      var security = SecurityContextHolder.getContext();
      var authentication = security.getAuthentication();
      f.source.track.set(true);
      try {
        new TransactionTemplate(f.tx).executeWithoutResult(status -> {
          assertEquals(1, writer.markFailed(TENANT, CHILD, "controlled"));
          assertNull(result.get(), "permit must only reach T1 after commit");
        });
      } finally {
        f.source.track.remove();
      }
      assertEquals(snapshot, TenantContext.snapshot());
      assertSame(security, SecurityContextHolder.getContext());
      assertSame(authentication, security.getAuthentication());
      assertOutsideTransactions();
      assertFalse(CONNECTION_LOGGER.isDebugEnabled());
    }
    assertEquals("FAILED", f.jdbc.queryForObject("SELECT status FROM export_jobs WHERE id=912", String.class));
    assertNotNull(result.get());
    assertEquals(expected, result.get().status());
    assertNull(result.get().plan());
    assertEquals(2, f.identityReads.get() - identityReads);
    assertEquals(2, f.source.identityQueries.get() - queries);
    assertEquals(Connection.TRANSACTION_SERIALIZABLE, f.isolation.get());
    assertEquals(f.anchorSession.get(), f.authSession.get());
    assertEquals(f.authSession.get(), f.identitySession.get());
  }

  private static void assertOutsideTransactions() {
    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
    assertTrue(TransactionSynchronizationManager.getResourceMap().isEmpty());
  }

  @Test void nativeD01JpaFixtureRejectsCustomIsolationBeforeObservationSql() throws Exception {
    LegacyApprovalCommitHooksTest.setup();
    try {
      var fixture = new LegacyApprovalCommitHooksTest();
      var run = fixture.run("UNKNOWN", null);
      var hint = new LegacyApprovalHint(1, LegacyApprovalHint.Kind.PARENT_UNKNOWN, null, run.getId(),
          run.getJobId(), null, LegacyApprovalHint.Change.UPDATED_ONE, LegacyApprovalHint.Outcome.UNKNOWN);
      var reads = new LegacyExportApprovalReadStore(LegacyApprovalCommitHooksTest.jdbc,
          LegacyApprovalCommitHooksTest.factory);
      var parents = spy(new LegacyApprovalObservationStore(LegacyApprovalCommitHooksTest.jdbc));
      var jpa = readerProxy(reads, parents, LegacyApprovalCommitHooksTest.tx);
      var failure = assertThrows(InvalidIsolationLevelException.class, () -> jpa.read(hint));
      assertTrue(failure.getMessage().contains("connection release mode is set to ON_CLOSE"), failure::getMessage);
      verifyNoInteractions(parents);

      var jdbc = readerProxy(reads, parents, new DataSourceTransactionManager(LegacyApprovalCommitHooksTest.ds));
      assertNotNull(jdbc.read(hint).observation());
      verify(parents).parent(1, run.getId());
      System.out.println("D01 native JPA isolation rejection: " + failure.getMessage());
    } finally {
      LegacyApprovalCommitHooksTest.close();
    }
  }

  private static LegacyApprovalObservationReader readerProxy(LegacyExportApprovalReadStore reads,
      LegacyApprovalObservationStore parents, PlatformTransactionManager manager) {
    var proxy = new ProxyFactory(new LegacyApprovalObservationReader(reads, parents));
    proxy.setProxyTargetClass(true);
    proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
    return (LegacyApprovalObservationReader) proxy.getProxy();
  }
}
