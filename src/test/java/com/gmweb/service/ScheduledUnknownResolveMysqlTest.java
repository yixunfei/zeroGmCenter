package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.*;
import jakarta.persistence.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.*;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.*;

/** Real isolated schema, physical MySQL waits, and actual audit SQL failure. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class ScheduledUnknownResolveMysqlTest {
  static String adminUrl,user,password,schema,url;
  static SessionFactory factory; static StandardServiceRegistry registry;
  static DriverManagerDataSource ds; static JdbcTemplate jdbc;
  static volatile boolean failParent,failCommit;
  static EntityManager em; static JpaTransactionManager tx;
  static ScheduledUnknownResolveService service; static Gates store;
  static class Gates extends ScheduledUnknownResolveStore {
    volatile Runnable candidate=()->{},beforeParent=()->{},parent=()->{},beforeChild=()->{},child=()->{},cas=()->{};
    Gates(JdbcTemplate j,EntityManagerFactory f){super(j,f);}
    @Override public Parent parent(long t,long id,boolean lock){if(lock)beforeParent.run();var p=super.parent(t,id,lock);if(lock)parent.run();else candidate.run();return p;}
    @Override public Child child(long t,long id){beforeChild.run();var c=super.child(t,id);child.run();return c;}
    @Override public int resolveExport(long t,Parent p,String o,Instant now){int n=super.resolveExport(t,p,o,now);if(n==1)cas.run();return n;}
    void reset(){candidate=beforeParent=parent=beforeChild=child=cas=()->{};}
  }
  @BeforeAll static void setup() throws Exception {
    String descriptor=System.getenv("GM_PLATFORM_MYSQL");assertThat(descriptor).isNotBlank();
    var d=new ObjectMapper().readTree(Files.readString(Path.of(descriptor)));
    adminUrl=d.path("url").asText();user=d.path("username").asText();password=Files.readString(Path.of(d.path("passwordFile").asText())).trim();
    schema="H20_MANUAL_D01_"+Long.toUnsignedString(System.nanoTime(),36);
    try(var c=DriverManager.getConnection(adminUrl,user,password);var s=c.createStatement()) {
      s.execute("CREATE SCHEMA `"+schema+"` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
      System.out.println("MYSQL server="+c.getMetaData().getDatabaseProductVersion()+" driver="+c.getMetaData().getDriverVersion()+" schema="+schema);
    }
    url=adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$","$1/"+schema+"$2");
    ds=new DriverManagerDataSource(url,user,password){
      @Override public Connection getConnection() throws SQLException {
        var connection=super.getConnection();
        return (Connection)java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class[]{Connection.class},(proxy,method,args)->{
          if(failParent && method.getName().equals("prepareStatement") && args[0].toString().startsWith("SELECT id,job_id,status")){failParent=false;throw new SQLTransientConnectionException("test parent connection failure");}
          try {
            Object result=method.invoke(connection,args);
            if(failCommit && method.getName().equals("commit")){failCommit=false;throw new SQLTransientConnectionException("test uncertain commit acknowledgement");}
            return result;
          } catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
        });
      }
    };jdbc=new JdbcTemplate(ds);
    registry=new StandardServiceRegistryBuilder().applySetting("hibernate.connection.datasource",ds).applySetting("hibernate.hbm2ddl.auto","create").build();
    var metadata=new MetadataSources(registry);
    for(Class<?> type:List.of(ScheduledJob.class,ScheduledJobRun.class,ExportJob.class,AuditLog.class,OperationTask.class))metadata.addAnnotatedClass(type);
    factory=metadata.buildMetadata().buildSessionFactory();
    jdbc.execute("ALTER TABLE scheduled_job_runs MODIFY finished_at TIMESTAMP NULL, MODIFY status VARCHAR(30) COLLATE utf8mb4_general_ci NOT NULL, MODIFY related_entity_type VARCHAR(30) COLLATE utf8mb4_general_ci NULL");
    jdbc.execute("ALTER TABLE export_jobs MODIFY created_at TIMESTAMP NOT NULL");
    System.out.println("STORAGE parent.finished_at=TIMESTAMP child.created_at=TIMESTAMP; parent axes PAD SPACE utf8mb4_general_ci");
    em=SharedEntityManagerCreator.createSharedEntityManager(factory);
    tx=new JpaTransactionManager(factory);tx.setDataSource(ds);tx.setJpaDialect(new HibernateJpaDialect());tx.afterPropertiesSet();
    var repositories=new JpaRepositoryFactory(em);
    store=new Gates(jdbc,factory);
    var scopes=mock(ScopeContextService.class);var tenant=new Tenant();when(scopes.findTenantForLegacyApprovalRead(1)).thenReturn(Optional.of(tenant));
    var target=new ScheduledUnknownResolveService(store,repositories.getRepository(ScheduledJobRunRepository.class),
        repositories.getRepository(OperationTaskRepository.class),repositories.getRepository(AuditLogRepository.class),mock(AuthorizationService.class),em,new ObjectMapper(),scopes);
    var receiverProxy=new ProxyFactory(new LegacyApprovalHintReceiver());
    receiverProxy.addAdvice(new TransactionInterceptor(tx,new AnnotationTransactionAttributeSource()));
    org.springframework.test.util.ReflectionTestUtils.setField(target,"commitHooks",
        new LegacyApprovalCommitHooks((LegacyApprovalHintReceiver)receiverProxy.getProxy(),new LegacyApprovalHookDiagnostics()));
    var sourceBoundary=new ProxyFactory(new LegacyApprovalSourceBoundary(mock(LegacyApprovalT1Coordinator.class)));
    sourceBoundary.addAdvice(new TransactionInterceptor(tx,new AnnotationTransactionAttributeSource()));
    org.springframework.test.util.ReflectionTestUtils.setField(target,"sourceDispatcher",
        new LegacyApprovalSourceDispatcher((LegacyApprovalSourceBoundary)sourceBoundary.getProxy()));
    var proxy=new ProxyFactory(target);proxy.addAdvice(new TransactionInterceptor(tx,new AnnotationTransactionAttributeSource()));
    service=(ScheduledUnknownResolveService)proxy.getProxy();
  }
  @AfterAll static void cleanup() throws Exception {
    if(factory!=null)factory.close();if(registry!=null)StandardServiceRegistryBuilder.destroy(registry);
    if(schema!=null)try(var c=DriverManager.getConnection(adminUrl,user,password);var s=c.createStatement()){
      s.execute("DROP SCHEMA `"+schema+"`");try(var r=s.executeQuery("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='"+schema+"'")){r.next();assertThat(r.getInt(1)).isZero();}
      System.out.println("CLEANUP schema="+schema+" absent=true");
    }
  }
  @BeforeEach void reset(){store.reset();jdbc.execute("DROP TRIGGER IF EXISTS manual_d01_reject");for(String table:List.of("audit_logs","scheduled_job_runs","scheduled_jobs","export_jobs"))jdbc.update("DELETE FROM "+table);}
  @AfterEach void clear(){store.reset();jdbc.execute("DROP TRIGGER IF EXISTS manual_d01_reject");TenantContext.clear();SecurityContextHolder.clearContext();}
  ScheduledJobRun fixture(String status) {
    return new TransactionTemplate(tx).execute(t->{
      var job=new ScheduledJob();job.setTenantId(1L);job.setJobKey(UUID.randomUUID().toString());job.setName("manual");job.setTaskType("EXPORT");job.setTargetRef("unused");job.setCronExpression("0 0 9 * * *");em.persist(job);
      var child=new ExportJob();child.setTenantId(1L);child.setQueryKey("manual");child.setStatus(status);child.setApprovalState("APPROVED");em.persist(child);
      var run=new ScheduledJobRun();run.setTenantId(1L);run.setJobId(job.getId());run.setIdempotencyKey(UUID.randomUUID().toString());run.setStatus("UNKNOWN");run.setRelatedEntityType("EXPORT");run.setRelatedEntityId(child.getId());run.setCancelRequested("keep");run.setErrorSummary("original");em.persist(run);em.flush();return run;
    });
  }
  ScheduledJobRun resolve(ScheduledJobRun run,String outcome,String actor){
    TenantContext.set(1L);var auth=new UsernamePasswordAuthenticationToken(actor,null,List.of());auth.setDetails(1L);SecurityContextHolder.getContext().setAuthentication(auth);
    try{return service.resolve(ScheduledUnknownResolveIdentity.current(),run.getId(),1,outcome,"checked child");}
    finally{TenantContext.clear();SecurityContextHolder.clearContext();}
  }
  static void await(CountDownLatch latch){try{if(!latch.await(15,TimeUnit.SECONDS))throw new AssertionError("gate timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}}
  int audits(){return jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action='SCHED_MANUAL_RESOLVE'",Integer.class);}
  @Test void atomicSuccessFailureAndRealAuditTriggerRollback(){
    for(String outcome:List.of("SUCCEEDED","FAILED")){
      var r=fixture(outcome);AtomicBoolean bound=new AtomicBoolean();
      store.cas=()->{assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();assertThat(TransactionSynchronizationManager.hasResource(ds)).isTrue();
        var j=DataSourceUtils.getConnection(ds);var h=em.unwrap(org.hibernate.Session.class).doReturningWork(c->c);assertThat(j).isSameAs(h);bound.set(true);};
      var completed=resolve(r,outcome,"operator");assertThat(completed.getStatus()).isEqualTo(outcome);assertThat(completed.getFinishedAt()).isCloseTo(Instant.now(),org.assertj.core.api.Assertions.within(5,java.time.temporal.ChronoUnit.SECONDS));assertThat(bound).isTrue();
    }
    assertThat(audits()).isEqualTo(2);store.reset();var r=fixture("FAILED");
    jdbc.execute("CREATE TRIGGER manual_d01_reject BEFORE INSERT ON audit_logs FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='manual test rejection'");
    assertThatThrownBy(()->resolve(r,"FAILED","operator")).isInstanceOf(RuntimeException.class);
    assertThat(jdbc.queryForObject("SELECT status FROM scheduled_job_runs WHERE id=?",String.class,r.getId())).isEqualTo("UNKNOWN");
    assertThat(jdbc.queryForObject("SELECT error_summary FROM scheduled_job_runs WHERE id=?",String.class,r.getId())).isEqualTo("original");assertThat(audits()).isEqualTo(2);
  }
  @Test void candidateReplacementIsRejected() throws Exception {
    var r=fixture("FAILED");CountDownLatch read=new CountDownLatch(1),release=new CountDownLatch(1);
    store.candidate=()->{read.countDown();await(release);};var pool=Executors.newSingleThreadExecutor();
    try{var a=pool.submit(()->resolve(r,"FAILED","operator"));await(read);
      jdbc.update("UPDATE scheduled_job_runs SET related_entity_id=related_entity_id+100 WHERE id=?",r.getId());release.countDown();
      assertThatThrownBy(()->a.get(15,TimeUnit.SECONDS)).hasCauseInstanceOf(ScheduledUnknownResolveException.class);
      assertThat(audits()).isZero();assertThat(jdbc.queryForObject("SELECT status FROM scheduled_job_runs WHERE id=?",String.class,r.getId())).isEqualTo("UNKNOWN");
    }finally{release.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(15,TimeUnit.SECONDS)).isTrue();}
  }
  void witness(long blocking,long waiting,String table,long id) throws Exception {
    long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
    String sql="SELECT COUNT(*) FROM performance_schema.data_lock_waits w JOIN performance_schema.data_locks b ON b.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID JOIN performance_schema.threads bt ON bt.THREAD_ID=b.THREAD_ID JOIN performance_schema.threads wt ON wt.THREAD_ID=w.REQUESTING_THREAD_ID WHERE bt.PROCESSLIST_ID=? AND wt.PROCESSLIST_ID=? AND b.OBJECT_SCHEMA=? AND b.OBJECT_NAME=? AND b.LOCK_DATA LIKE ?";
    while(System.nanoTime()<end){if(jdbc.queryForObject(sql,Integer.class,blocking,waiting,schema,table,"%"+id+"%")>0){System.out.println("WAIT blocker="+blocking+" waiter="+waiting+" target="+table+":"+id);return;}java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));}
    throw new AssertionError("target row wait not observed");
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"alpha,beta","beta,alpha"})
  void manualChildLockBlocksRealRetryAndParentLockBlocksSecondOperator(String first,String second) throws Exception {
    var r=fixture("FAILED");CountDownLatch locked=new CountDownLatch(1),release=new CountDownLatch(1),secondEntered=new CountDownLatch(1);AtomicLong blocker=new AtomicLong(),secondId=new AtomicLong();
    store.beforeParent=()->{if(second.equals(SecurityContextHolder.getContext().getAuthentication().getName())){secondId.set(jdbc.queryForObject("SELECT CONNECTION_ID()",Long.class));secondEntered.countDown();}};
    store.child=()->{blocker.set(jdbc.queryForObject("SELECT CONNECTION_ID()",Long.class));locked.countDown();await(release);};
    var pool=Executors.newFixedThreadPool(4);
    try(var retry=ds.getConnection();var replacement=ds.getConnection()){
      retry.setAutoCommit(false);replacement.setAutoCommit(false);
      long retryId=id(retry),replacementId=id(replacement);
      var a=pool.submit(()->resolve(r,"FAILED",first));await(locked);
      var b=pool.submit(()->{int n=claim(retry,r);retry.commit();return n;});
      var c=pool.submit(()->{try{return resolve(r,"FAILED",second).getStatus();}catch(ScheduledUnknownResolveException e){return e.reason().name();}});await(secondEntered);
      var d=pool.submit(()->{try(var ps=replacement.prepareStatement("UPDATE scheduled_job_runs SET related_entity_id=999 WHERE tenant_id=1 AND id=? AND status='UNKNOWN'")){ps.setLong(1,r.getId());int n=ps.executeUpdate();replacement.commit();return n;}});
      witness(blocker.get(),retryId,"export_jobs",r.getRelatedEntityId());witness(blocker.get(),secondId.get(),"scheduled_job_runs",r.getId());witness(blocker.get(),replacementId,"scheduled_job_runs",r.getId());release.countDown();
      assertThat(a.get(15,TimeUnit.SECONDS).getStatus()).isEqualTo("FAILED");assertThat(b.get(15,TimeUnit.SECONDS)).isEqualTo(1);assertThat(c.get(15,TimeUnit.SECONDS)).isEqualTo("PARENT_NOT_UNKNOWN");assertThat(d.get(15,TimeUnit.SECONDS)).isZero();assertThat(audits()).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT operator FROM audit_logs WHERE action='SCHED_MANUAL_RESOLVE'",String.class)).isEqualTo(first);
      assertThat(jdbc.queryForObject("SELECT status FROM export_jobs WHERE id=?",String.class,r.getRelatedEntityId())).isEqualTo("RUNNING");
    }finally{release.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(15,TimeUnit.SECONDS)).isTrue();}
  }
  int claim(Connection c,ScheduledJobRun r){return new ExportJobApprovalSql(new JdbcTemplate(new SingleConnectionDataSource(c,true)),factory,new LegacyExportApprovalValidityConfig("")).claim(1,r.getRelatedEntityId());}
  static long id(Connection c)throws SQLException{try(var s=c.createStatement();var r=s.executeQuery("SELECT CONNECTION_ID()")){r.next();return r.getLong(1);}}
  @Test void retryCommitsBeforeChildLockAndCurrentStateWins() throws Exception {
    var r=fixture("FAILED");CountDownLatch before=new CountDownLatch(1),release=new CountDownLatch(1);store.beforeChild=()->{before.countDown();await(release);};var pool=Executors.newSingleThreadExecutor();
    try{var a=pool.submit(()->resolve(r,"FAILED","operator"));await(before);try(var connection=ds.getConnection()){assertThat(claim(connection,r)).isEqualTo(1);}release.countDown();
      try{a.get(15,TimeUnit.SECONDS);fail("active child accepted");}catch(ExecutionException e){assertThat(e.getCause()).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,x->assertThat(x.reason().name()).isEqualTo("CHILD_ACTIVE"));}
      assertThat(audits()).isZero();assertThat(jdbc.queryForObject("SELECT status FROM scheduled_job_runs WHERE id=?",String.class,r.getId())).isEqualTo("UNKNOWN");
    }finally{release.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(15,TimeUnit.SECONDS)).isTrue();}
  }
  @Test void exactCasRejectsCollationTokenTenantAndChildContrasts() {
    var r=fixture("SUCCEEDED");
    new TransactionTemplate(tx).executeWithoutResult(t->{
      var original=store.parent(1,r.getId(),true);
      for(String status:List.of("unknown","UNKNOWN ")){jdbc.update("UPDATE scheduled_job_runs SET status=? WHERE id=?",status,r.getId());assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduled_job_runs WHERE id=? AND status='UNKNOWN'",Integer.class,r.getId())).isEqualTo(1);assertThat(store.resolveExport(1,original,"SUCCEEDED",Instant.now())).isZero();}
      jdbc.update("UPDATE scheduled_job_runs SET status='UNKNOWN' WHERE id=?",r.getId());
      for(String type:List.of("export","EXPORT ")){jdbc.update("UPDATE scheduled_job_runs SET related_entity_type=? WHERE id=?",type,r.getId());assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduled_job_runs WHERE id=? AND related_entity_type='EXPORT'",Integer.class,r.getId())).isEqualTo(1);assertThat(store.resolveExport(1,original,"SUCCEEDED",Instant.now())).isZero();}
      jdbc.update("UPDATE scheduled_job_runs SET related_entity_type='EXPORT',fencing_token=2 WHERE id=?",r.getId());assertThat(store.resolveExport(1,original,"SUCCEEDED",Instant.now())).isZero();
      jdbc.update("UPDATE scheduled_job_runs SET fencing_token=1,related_entity_id=999 WHERE id=?",r.getId());assertThat(store.resolveExport(1,original,"SUCCEEDED",Instant.now())).isZero();
      jdbc.update("UPDATE scheduled_job_runs SET related_entity_id=? WHERE id=?",r.getRelatedEntityId(),r.getId());assertThat(store.resolveExport(2,original,"SUCCEEDED",Instant.now())).isZero();t.setRollbackOnly();
    });assertThat(audits()).isZero();
  }

  @Test void jdbcFailureAndUncertainCommitAreUnavailable() {
    var r=fixture("FAILED");failParent=true;
    var mapper=new com.gmweb.web.ScheduledUnknownResolveErrorMapper();
    try{resolve(r,"FAILED","operator");fail("injected SELECT failure ignored");}catch(RuntimeException e){assertThat(mapper.classify(e,null,true).status()).isEqualTo(503);}
    assertThat(jdbc.queryForObject("SELECT status FROM scheduled_job_runs WHERE id=?",String.class,r.getId())).isEqualTo("UNKNOWN");assertThat(audits()).isZero();
    failCommit=true;
    try{resolve(r,"FAILED","operator");fail("injected commit failure ignored");}catch(RuntimeException e){assertThat(mapper.classify(e,null,true).status()).isEqualTo(503);}
    // The commit was forwarded. No assertion that an acknowledgement failure means no commit.
    System.out.println("FAULT SELECT rolled back; commit forwarded then failed acknowledgement, outcome intentionally not asserted");
  }

  @Test void completionCommittedBeforeChildLockIsObserved() throws Exception {
    var r=fixture("RUNNING");CountDownLatch before=new CountDownLatch(1),release=new CountDownLatch(1);store.beforeChild=()->{before.countDown();await(release);};var pool=Executors.newSingleThreadExecutor();
    try{var a=pool.submit(()->resolve(r,"SUCCEEDED","operator"));await(before);assertThat(jdbc.update("UPDATE export_jobs SET status='SUCCEEDED' WHERE tenant_id=1 AND id=? AND status='RUNNING'",r.getRelatedEntityId())).isEqualTo(1);release.countDown();assertThat(a.get(15,TimeUnit.SECONDS).getStatus()).isEqualTo("SUCCEEDED");assertThat(audits()).isEqualTo(1);}
    finally{release.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(15,TimeUnit.SECONDS)).isTrue();}
  }

}
