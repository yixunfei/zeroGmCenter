package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.*;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.*;

/** Same real SQL/proxy tests on H2 and an isolated MySQL schema; no mocked CAS results. */
class LegacyApprovalCommitHooksTest {
  @Configuration @EnableTransactionManagement(proxyTargetClass=true) static class Transactions { }
  static AnnotationConfigApplicationContext context;
  static SessionFactory factory; static StandardServiceRegistry registry;
  static DriverManagerDataSource ds; static JdbcTemplate jdbc; static JpaTransactionManager tx;
  static String admin,user,password,schema,url; static boolean mysql,commitFault;
  static ExportJobRepository children; static ScheduledJobRepository jobs; static ScheduledJobRunRepository runs;
  static LegacyApprovalCommitHooks hooks; static LegacyExportFailureService failure;
  static LegacyApprovalParentWriteService parent; static ExportJobService exports;
  static LegacyExportApprovalExpiryService expiry; static LegacyExportArtifactCompletionService completion;
  static ScheduledUnknownResolveService manual;
  static List<LegacyApprovalHint> received=new ArrayList<>(); static int pending; static boolean receiverFails;
  static class Receiver extends LegacyApprovalHintReceiver {
    void verifyBoundary(long tenant) {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      assertThat(TransactionSynchronizationManager.hasResource(factory)).isFalse();
      assertThat(TransactionSynchronizationManager.hasResource(ds)).isFalse();
      assertThat(TenantContext.snapshot()).isEqualTo(new TenantContext.Snapshot(tenant,null,null,null,null,null));
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
    @Override @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public void committed(LegacyApprovalHint hint) {
      verifyBoundary(hint.tenantId()); received.add(hint);
      if(receiverFails) { TenantContext.setZone(999L); throw new IllegalStateException("controlled receiver failure"); }
    }
    @Override @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public void pending(LegacyApprovalPendingObservation request) { verifyBoundary(request.tenantId()); pending++; }
  }
  @BeforeAll static void setup() throws Exception {
    String descriptor=System.getenv("EVENT_HOOKS_MYSQL"); mysql=descriptor!=null;
    user="sa";password="";url="jdbc:h2:mem:event_hooks;MODE=MySQL;DB_CLOSE_DELAY=-1";
    if(mysql) {
      var d=new ObjectMapper().readTree(Files.readString(Path.of(descriptor)));
      admin=d.path("url").asText();user=d.path("username").asText();password=Files.readString(Path.of(d.path("passwordFile").asText())).trim();
      schema="H20_HOOKS_"+Long.toUnsignedString(System.nanoTime(),36);
      try(var c=DriverManager.getConnection(admin,user,password);var s=c.createStatement()) {
        s.execute("CREATE SCHEMA `"+schema+"`");
        System.out.println("DATABASE "+c.getMetaData().getDatabaseProductVersion()+" DRIVER "+c.getMetaData().getDriverVersion());
      }
      url=admin.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$","$1/"+schema+"$2");
    }
    ds=new DriverManagerDataSource(url,user,password) {
      @Override public Connection getConnection() throws SQLException {
        var c=super.getConnection();
        return (Connection)java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class[]{Connection.class},(p,m,a)->{
          if(m.getName().equals("commit") && commitFault){commitFault=false;c.rollback();throw new SQLTransientConnectionException("controlled commit failure");}
          try{return m.invoke(c,a);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
        });
      }
    };
    jdbc=new JdbcTemplate(ds);
    registry=new StandardServiceRegistryBuilder().applySetting("hibernate.connection.datasource",ds)
        .applySetting("hibernate.hbm2ddl.auto","create").applySetting("hibernate.physical_naming_strategy","org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy").build();
    var metadata=new MetadataSources(registry);
    for(Class<?> type:List.of(ScheduledJob.class,ScheduledJobRun.class,ExportJob.class,AuditLog.class,
        OperationTask.class,LegacyExportArtifactFact.class,ScheduledRunOnceEvent.class))metadata.addAnnotatedClass(type);
    factory=metadata.buildMetadata().buildSessionFactory();
    var em=SharedEntityManagerCreator.createSharedEntityManager(factory);
    tx=new JpaTransactionManager(factory);tx.setDataSource(ds);tx.setJpaDialect(new HibernateJpaDialect());tx.afterPropertiesSet();
    var repos=new JpaRepositoryFactory(em);
    repos.addRepositoryProxyPostProcessor((proxy,info)->proxy.addAdvice(
        new org.springframework.transaction.interceptor.TransactionInterceptor(tx,
            new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource())));
    var approvals=new ExportJobApprovalStore(jdbc,new ExportJobApprovalSql(jdbc,factory,new LegacyExportApprovalValidityConfig("900")));
    children=repos.getRepository(ExportJobRepository.class,new ExportJobClaimRepositoryImpl(approvals));jobs=repos.getRepository(ScheduledJobRepository.class);
    runs=repos.getRepository(ScheduledJobRunRepository.class);
    var audit=new AuditService(repos.getRepository(AuditLogRepository.class));
    var sql=new LegacyExportArtifactSql(jdbc,factory);
    context=new AnnotationConfigApplicationContext();context.register(Transactions.class);
    context.registerBean("transactionManager",JpaTransactionManager.class,()->tx);
    context.registerBean(LegacyApprovalHintReceiver.class,Receiver::new);
    context.registerBean(LegacyApprovalHookDiagnostics.class,()->new LegacyApprovalHookDiagnostics(){
      @Override public void observeFailed(long tenant){throw new IllegalStateException("controlled diagnostic failure");}
    });
    context.registerBean(LegacyApprovalCommitHooks.class);
    context.registerBean(LegacyApprovalSourceBoundary.class, LegacyApprovalEventSourceTest.CountingBoundary::new);
    context.registerBean(LegacyApprovalSourceDispatcher.class);
    context.registerBean(LegacyExportFailureService.class,()->new LegacyExportFailureService(sql,context.getBean(LegacyApprovalCommitHooks.class)));
    context.registerBean(LegacyApprovalParentWriteService.class,()->new LegacyApprovalParentWriteService(runs,jobs,
        new LegacyApprovalObservationStore(jdbc),context.getBean(LegacyApprovalCommitHooks.class)));
    context.registerBean(LegacyExportApprovalExpiryService.class,()->new LegacyExportApprovalExpiryService(approvals,audit));
    context.registerBean(LegacyExportArtifactCompletionService.class,()->new LegacyExportArtifactCompletionService(sql,repos.getRepository(LegacyExportArtifactFactRepository.class),children,900));
    context.registerBean(LegacyExportExecutionSubjectService.class,
        () -> new LegacyExportExecutionSubjectService(jdbc, factory));
    context.registerBean(ExportJobService.class,()->new ExportJobService(children,approvals,null,null,null,null,null,null,null,null,null,null,sql,audit,null,null));
    var scopes=mock(ScopeContextService.class);when(scopes.findTenantForLegacyApprovalRead(1)).thenReturn(Optional.of(new Tenant()));
    context.registerBean(ScheduledUnknownResolveService.class,()->new ScheduledUnknownResolveService(new ScheduledUnknownResolveStore(jdbc,factory),runs,
        repos.getRepository(OperationTaskRepository.class),repos.getRepository(AuditLogRepository.class),mock(AuthorizationService.class),em,new ObjectMapper(),scopes));
    context.registerBean(ScheduledRunProtocol.class,()->new ScheduledRunProtocol(jobs,runs,
        mock(ScheduledJobClaimRepository.class),mock(OperationTaskRepository.class),children,
        mock(CommandEngineService.class),context.getBean(ExportJobService.class),mock(QueryEngineService.class),
        mock(ScheduledExecutionPolicy.class),audit,mock(com.gmweb.notification.NotificationService.class),
        mock(RunOnceEventService.class),300,1));
    context.refresh();hooks=context.getBean(LegacyApprovalCommitHooks.class);failure=context.getBean(LegacyExportFailureService.class);
    parent=context.getBean(LegacyApprovalParentWriteService.class);exports=context.getBean(ExportJobService.class);
    expiry=context.getBean(LegacyExportApprovalExpiryService.class);completion=context.getBean(LegacyExportArtifactCompletionService.class);
    manual=context.getBean(ScheduledUnknownResolveService.class);
  }
  @AfterAll static void close() throws Exception {
    if(context!=null)context.close();if(factory!=null)factory.close();if(registry!=null)StandardServiceRegistryBuilder.destroy(registry);
    if(mysql && schema!=null)try(var c=DriverManager.getConnection(admin,user,password);var s=c.createStatement()) {
      s.execute("DROP SCHEMA `"+schema+"`");
      try(var r=s.executeQuery("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='"+schema+"'")){r.next();assertThat(r.getInt(1)).isZero();}
      System.out.println("CLEANUP schema="+schema+" absent=true");
    }
  }
  @BeforeEach void clear() {
    for(String table:List.of("audit_logs","scheduled_run_once_events","scheduled_job_runs","scheduled_jobs","legacy_export_artifact_facts","export_jobs"))jdbc.update("DELETE FROM "+table);
    received.clear();pending=0;receiverFails=false;commitFault=false;
    TenantContext.set(1L);TenantContext.setGame(8L);TenantContext.setEnvironment(9L);TenantContext.setZone(10L);TenantContext.setActor("caller");TenantContext.setTrace("trace");
    var auth=new UsernamePasswordAuthenticationToken("operator",null,List.of());auth.setDetails(1L);
    SecurityContextHolder.getContext().setAuthentication(auth);
  }
  @AfterEach void contextClean(){TenantContext.clear();SecurityContextHolder.clearContext();}
  ExportJob child(String status,String approval) {
    var c=new ExportJob();c.setTenantId(1L);c.setQueryKey("hooks");c.setFormat("CSV");c.setRequestedBy("owner");c.setStatus(status);c.setApprovalState(approval);return children.saveAndFlush(c);
  }
  ScheduledJobRun run(String status,Long child) {
    var j=new ScheduledJob();j.setTenantId(1L);j.setJobKey(UUID.randomUUID().toString());j.setName("hooks");j.setTaskType("EXPORT");j.setTargetRef("unused");j.setCronExpression("0 0 9 * * *");j=jobs.saveAndFlush(j);
    var r=new ScheduledJobRun();r.setTenantId(1L);r.setJobId(j.getId());r.setIdempotencyKey(UUID.randomUUID().toString());r.setStatus(status);
    if(child!=null){r.setRelatedEntityType("EXPORT");r.setRelatedEntityId(child);}return runs.saveAndFlush(r);
  }
  TransactionTemplate transaction(){return new TransactionTemplate(tx);}
  String status(long child){return jdbc.queryForObject("SELECT status FROM export_jobs WHERE id=?",String.class,child);}
  void kinds(LegacyApprovalHint.Kind... kinds){assertThat(received).extracting(LegacyApprovalHint::kind).containsExactly(kinds);}
  @Test void requiredCommitRollbackOnlyAndCommitFailure() {
    var c=child("RUNNING","APPROVED");
    transaction().execute(s->{assertThat(failure.markFailed(1,c.getId(),"private")).isOne();assertThat(received).isEmpty();return null;});
    kinds(LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL);assertThat(status(c.getId())).isEqualTo("FAILED");
    assertThat(failure.markFailed(1,c.getId(),"again")).isZero();assertThat(received).hasSize(1);
    received.clear();var rollback=child("RUNNING","APPROVED");
    transaction().execute(s->{failure.markFailed(1,rollback.getId(),"private");s.setRollbackOnly();return null;});
    assertThat(received).isEmpty();assertThat(status(rollback.getId())).isEqualTo("RUNNING");
    assertThatThrownBy(()->transaction().execute(s->{failure.markFailed(1,rollback.getId(),"private");throw new IllegalArgumentException("rollback");})).isInstanceOf(IllegalArgumentException.class);
    assertThat(received).isEmpty();
    assertThatThrownBy(()->transaction().execute(s->{failure.markFailed(1,rollback.getId(),"private");commitFault=true;return null;})).isInstanceOf(RuntimeException.class);
    assertThat(received).isEmpty();assertThat(status(rollback.getId())).isEqualTo("RUNNING");
    assertThatThrownBy(()->hooks.register(LegacyApprovalHint.child(1,rollback.getId(),LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL,LegacyApprovalHint.Outcome.FAILED))).isInstanceOf(IllegalStateException.class);
  }
  @Test void parentActualCasAndZeroRows() {
    var c=child("PENDING_APPROVAL","PENDING");var r=run("SUBMITTING",null);
    transaction().execute(s->{assertThat(parent.settleOk(r.getId(),1,1,"EXPORT",c.getId())).isOne();assertThat(received).isEmpty();return null;});
    kinds(LegacyApprovalHint.Kind.APPROVAL_PENDING);
    assertThat(parent.settleOk(r.getId(),1,1,"EXPORT",c.getId())).isZero();assertThat(received).hasSize(1);
    received.clear();transaction().execute(s->{assertThat(parent.markUnknown(r.getId(),1,1,c.getId(),"private",Instant.now())).isOne();assertThat(received).isEmpty();return null;});
    kinds(LegacyApprovalHint.Kind.PARENT_UNKNOWN);assertThat(received.get(0).childAnchor()).isEqualTo(c.getId());
    assertThat(parent.markUnknown(r.getId(),1,1,c.getId(),"again",Instant.now())).isZero();assertThat(received).hasSize(1);
    received.clear();var unlinked=run("SUBMITTING",null);
    transaction().execute(s->{assertThat(parent.markUnknownFromSubmitting(unlinked.getId(),1,1,Instant.now())).isOne();assertThat(received).isEmpty();return null;});
    kinds(LegacyApprovalHint.Kind.PARENT_UNKNOWN);assertThat(received.get(0).childAnchor()).isNull();
    assertThat(parent.markUnknownFromSubmitting(unlinked.getId(),1,1,Instant.now())).isZero();assertThat(received).hasSize(1);
    received.clear();var rolled=run("SUBMITTING",null);
    transaction().execute(s->{parent.settleOk(rolled.getId(),1,1,"EXPORT",c.getId());s.setRollbackOnly();return null;});
    assertThat(received).isEmpty();assertThat(runs.findById(rolled.getId()).orElseThrow().getStatus()).isEqualTo("SUBMITTING");
    jdbc.update("UPDATE scheduled_jobs SET task_type='COMMAND' WHERE id=?",rolled.getJobId());
    parent.markUnknownFromSubmitting(rolled.getId(),1,1,Instant.now());assertThat(received).isEmpty();
    var joined=run("SUBMITTING",null);
    transaction().execute(s->{
      assertThat(parent.settleOk(joined.getId(),1,1,"EXPORT",c.getId())).isOne();
      assertThat(parent.markUnknown(joined.getId(),1,1,c.getId(),"private",Instant.now())).isOne();
      assertThat(received).isEmpty();return null;
    });
    kinds(LegacyApprovalHint.Kind.APPROVAL_PENDING,LegacyApprovalHint.Kind.PARENT_UNKNOWN);
    assertThat(received).allSatisfy(h->assertThat(h.childAnchor()).isEqualTo(c.getId()));
  }
  @Test void decisionsExpiryAndAuditRollback() {
    var c=child("PENDING_APPROVAL","PENDING");
    transaction().execute(s->{assertThat(exports.approve(c.getId(),false,"operator").getStatus()).isEqualTo("REJECTED");assertThat(received).isEmpty();return null;});
    kinds(LegacyApprovalHint.Kind.APPROVAL_DECIDED,LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL);
    exports.approve(c.getId(),false,"operator");assertThat(received).hasSize(2);
    received.clear();var approved=child("PENDING_APPROVAL","PENDING");exports.approve(approved.getId(),true,"operator");kinds(LegacyApprovalHint.Kind.APPROVAL_DECIDED);
    received.clear();jdbc.update("UPDATE export_jobs SET approval_valid_until="+(mysql?"DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 60 SECOND)":"DATEADD('SECOND', -60, CURRENT_TIMESTAMP(6))")+" WHERE id=?",approved.getId());
    transaction().execute(s->{assertThat(expiry.expireIfDue(1,approved.getId())).isTrue();assertThat(received).isEmpty();return null;});
    kinds(LegacyApprovalHint.Kind.APPROVAL_EXPIRED,LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL);
    assertThat(expiry.expireIfDue(1,approved.getId())).isFalse();exports.approve(approved.getId(),true,"operator");assertThat(received).hasSize(2);
    received.clear();var failed=child("PENDING_APPROVAL","PENDING");
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT hooks_reject CHECK (NOT (action = 'EXPORT_APPROVED' AND detail='exportJobId="+failed.getId()+"'))");
    try{assertThatThrownBy(()->exports.approve(failed.getId(),true,"operator")).isInstanceOf(RuntimeException.class);}
    finally{jdbc.execute("ALTER TABLE audit_logs DROP "+(mysql?"CHECK":"CONSTRAINT")+" hooks_reject");}
    assertThat(status(failed.getId())).isEqualTo("PENDING_APPROVAL");assertThat(received).isEmpty();
  }
  LegacyExportArtifactDraft draft(ExportJob c) {
    var definition=new QueryDefinition();definition.setId(5L);definition.setTenantId(1L);definition.setVersion(0L);definition.setQueryKey("hooks");definition.setSourceKind("JPA");definition.setSourceRef("audit-logs");definition.setStatus("PUBLISHED");definition.setExportAllowed(true);definition.setDefinitionJson("{\"fields\":[\"action\"]}");
    return new LegacyExportArtifactFactory().capture(c,ResolvedDefinition.of(definition),
        ExportProjectionPlan.of(ExportProjectionPlan.CURRENT_VERSION,List.of(new ExportColumnRule("action",ExportColumnRule.CLEAR,null,ExportColumnRule.PRESENT))),List.of("action"),Map.of(),Map.of(),
        new LegacyExportArtifactFacts.ArtifactScope(new LegacyArtifactScope(null,null,null),null,null,null),"exports/1/"+c.getId(),"watermark",new byte[]{1},1);
  }
  @Test void completionAndReceiverDiagnosticFailureCannotRewriteSuccess() {
    var snapshot=TenantContext.snapshot();var security=SecurityContextHolder.getContext();receiverFails=true;
    var c=child("RUNNING","APPROVED");var d=draft(c);
    transaction().execute(s->{assertThat(completion.complete(1,c.getId(),d,"token").getStatus()).isEqualTo("SUCCEEDED");assertThat(received).isEmpty();return null;});
    kinds(LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL);assertThat(status(c.getId())).isEqualTo("SUCCEEDED");
    assertThat(failure.markFailed(1,c.getId(),"late")).isZero();
    assertThatThrownBy(()->completion.complete(1,c.getId(),d,"second")).isInstanceOf(RuntimeException.class);assertThat(received).hasSize(1);
    assertThat(TenantContext.snapshot()).isEqualTo(snapshot);assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    received.clear();var rollback=child("RUNNING","APPROVED");
    transaction().execute(s->{completion.complete(1,rollback.getId(),draft(rollback),"token2");s.setRollbackOnly();return null;});
    assertThat(received).isEmpty();assertThat(status(rollback.getId())).isEqualTo("RUNNING");
    var request=new LegacyApprovalPendingObservation(1,2,3,4);hooks.pending(request);assertThat(pending).isOne();assertThat(received).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_run_once_events",Long.class)).isZero();
  }
  @Test void protocolReceiverFailureDoesNotRenewAndRecoveryRequestIsSeparate() {
    receiverFails=true;
    var c=child("PENDING_APPROVAL","PENDING");var r=run("SUBMITTING",null);
    var protocol=context.getBean(ScheduledRunProtocol.class);
    assertThat(protocol.settleWithChild(1,r.getId(),1,new ScheduledRunProtocol.ChildRef("EXPORT",c.getId()),"worker",true)).isOne();
    kinds(LegacyApprovalHint.Kind.APPROVAL_PENDING);
    protocol.observeSubmittedRecovery(1,r.getId());assertThat(pending).isOne();assertThat(received).hasSize(1);
    protocol.settleFromChild(1,r.getId(),"worker");
    kinds(LegacyApprovalHint.Kind.APPROVAL_PENDING,LegacyApprovalHint.Kind.PARENT_UNKNOWN);
    var current=runs.findById(r.getId()).orElseThrow();assertThat(current.getStatus()).isEqualTo("UNKNOWN");assertThat(current.getAttemptCount()).isZero();
    protocol.observeSubmittedRecovery(1,r.getId());assertThat(pending).isOne();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_run_once_events",Long.class)).isZero();
  }
  @Test void manualRequiresNewSurvivesOuterRollbackAndAuditFailureDoesNotEmit() {
    var c=child("SUCCEEDED","APPROVED");var r=run("UNKNOWN",c.getId());
    transaction().execute(s->{manual.resolve(ScheduledUnknownResolveIdentity.current(),r.getId(),1,"SUCCEEDED","checked");kinds(LegacyApprovalHint.Kind.MANUAL_RESOLVED);s.setRollbackOnly();return null;});
    assertThat(runs.findById(r.getId()).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    assertThatThrownBy(()->manual.resolve(ScheduledUnknownResolveIdentity.current(),r.getId(),1,"SUCCEEDED","checked")).isInstanceOf(ScheduledUnknownResolveException.class);assertThat(received).hasSize(1);
    received.clear();var failed=run("UNKNOWN",c.getId());
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT hooks_reject CHECK (NOT (action = 'SCHED_MANUAL_RESOLVE' AND target='scheduled-job-run:"+failed.getId()+"'))");
    try{assertThatThrownBy(()->manual.resolve(ScheduledUnknownResolveIdentity.current(),failed.getId(),1,"SUCCEEDED","checked")).isInstanceOf(RuntimeException.class);}
    finally{jdbc.execute("ALTER TABLE audit_logs DROP "+(mysql?"CHECK":"CONSTRAINT")+" hooks_reject");}
    assertThat(received).isEmpty();assertThat(runs.findById(failed.getId()).orElseThrow().getStatus()).isEqualTo("UNKNOWN");
  }
  @Test void atomicOwnerRollbacksAndCommittedBusinessAuditsSurviveReceiverFailure() {
    var c=child("PENDING_APPROVAL","PENDING");
    transaction().execute(s->{exports.approve(c.getId(),true,"operator");assertThat(received).isEmpty();s.setRollbackOnly();return null;});
    assertThat(status(c.getId())).isEqualTo("PENDING_APPROVAL");assertThat(received).isEmpty();
    receiverFails=true;var snapshot=TenantContext.snapshot();var security=SecurityContextHolder.getContext();
    assertThat(exports.approve(c.getId(),true,"operator").getApprovalState()).isEqualTo("APPROVED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_APPROVED'",Long.class)).isOne();
    assertThat(TenantContext.snapshot()).isEqualTo(snapshot);assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    jdbc.update("UPDATE export_jobs SET approval_valid_until="+(mysql?"DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 60 SECOND)":"DATEADD('SECOND', -60, CURRENT_TIMESTAMP(6))")+" WHERE id=?",c.getId());
    received.clear();
    transaction().execute(s->{assertThat(expiry.expireIfDue(1,c.getId())).isTrue();assertThat(received).isEmpty();s.setRollbackOnly();return null;});
    assertThat(received).isEmpty();assertThat(status(c.getId())).isEqualTo("PENDING");
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT hooks_expiry_reject CHECK (action <> 'EXPORT_APPROVAL_EXPIRED')");
    try { assertThatThrownBy(()->expiry.expireIfDue(1,c.getId())).isInstanceOf(RuntimeException.class); }
    finally { jdbc.execute("ALTER TABLE audit_logs DROP "+(mysql?"CHECK":"CONSTRAINT")+" hooks_expiry_reject"); }
    assertThat(received).isEmpty();assertThat(status(c.getId())).isEqualTo("PENDING");
    assertThat(expiry.expireIfDue(1,c.getId())).isTrue();
    kinds(LegacyApprovalHint.Kind.APPROVAL_EXPIRED,LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_APPROVAL_EXPIRED'",Long.class)).isOne();
    assertThat(failure.markFailed(1,c.getId(),"late")).isZero();assertThat(received).hasSize(2);
    received.clear();var r=run("SUBMITTING",null);
    transaction().execute(s->{parent.markUnknownFromSubmitting(r.getId(),1,1,Instant.now());s.setRollbackOnly();return null;});
    assertThat(received).isEmpty();assertThat(runs.findById(r.getId()).orElseThrow().getStatus()).isEqualTo("SUBMITTING");
    var manualRun=run("UNKNOWN",child("FAILED","APPROVED").getId());
    assertThatThrownBy(()->manual.resolve(ScheduledUnknownResolveIdentity.current(),manualRun.getId(),2,"FAILED","checked")).isInstanceOf(ScheduledUnknownResolveException.class);
    assertThat(received).isEmpty();
    manual.resolve(ScheduledUnknownResolveIdentity.current(),manualRun.getId(),1,"FAILED","checked");
    kinds(LegacyApprovalHint.Kind.MANUAL_RESOLVED);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='SCHED_MANUAL_RESOLVE'",Long.class)).isOne();
    assertThat(TenantContext.snapshot()).isEqualTo(snapshot);assertThat(SecurityContextHolder.getContext()).isSameAs(security);
  }

}
