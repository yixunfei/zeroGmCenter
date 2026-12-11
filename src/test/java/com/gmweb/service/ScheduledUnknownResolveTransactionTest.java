package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(properties={"app.scheduler.enabled=false","app.scheduler.recovery.enabled=false"})
class ScheduledUnknownResolveTransactionTest {
  @Autowired ScheduledUnknownResolveService service;
  @Autowired ScheduledRunProtocol protocol;
  @org.springframework.boot.test.mock.mockito.SpyBean ScheduledUnknownResolveStore store;
  @Autowired ScheduledJobRepository jobs;
  @Autowired ScheduledJobRunRepository runs;
  @Autowired ExportJobRepository children;
  @Autowired TenantRepository tenants;
  @Autowired JdbcTemplate jdbc;
  @Autowired javax.sql.DataSource dataSource;
  @jakarta.persistence.PersistenceContext jakarta.persistence.EntityManager entities;
  @MockBean AuthorizationService authorization;
  long tenant;
  List<Long> parentIds=new ArrayList<>(),jobIds=new ArrayList<>(),childIds=new ArrayList<>();
  @BeforeEach void identity() {
    tenant=tenants.findByTenantKey("default").orElseThrow().getId();TenantContext.set(tenant);
    var auth=new UsernamePasswordAuthenticationToken("manual-d01",null,List.of());auth.setDetails(tenant);
    SecurityContextHolder.getContext().setAuthentication(auth);
  }
  @AfterEach void cleanup() {
    org.mockito.Mockito.reset(store);
    jdbc.execute("SET REFERENTIAL_INTEGRITY TRUE");
    jdbc.execute("ALTER TABLE audit_logs DROP CONSTRAINT IF EXISTS manual_d01_reject");
    for(long id:parentIds) { jdbc.update("DELETE FROM audit_logs WHERE tenant_id=? AND target=?",tenant,"scheduled-job-run:"+id);runs.deleteById(id); }
    for(long id:jobIds) jobs.deleteById(id);
    for(long id:childIds) children.deleteById(id);
    TenantContext.clear();SecurityContextHolder.clearContext();
  }
  ScheduledJobRun fixture(String status,String approval) {
    ScheduledJob j=new ScheduledJob();j.setTenantId(tenant);j.setJobKey("manual-d01-"+UUID.randomUUID());j.setName("manual");j.setTaskType("EXPORT");j.setTargetRef("unused");j.setCronExpression("0 0 9 * * *");j=jobs.saveAndFlush(j);jobIds.add(j.getId());
    ExportJob child=new ExportJob();child.setTenantId(tenant);child.setQueryKey("manual-d01");child.setStatus(status);child.setApprovalState(approval);child=children.saveAndFlush(child);childIds.add(child.getId());
    ScheduledJobRun r=new ScheduledJobRun();r.setTenantId(tenant);r.setJobId(j.getId());r.setIdempotencyKey("manual-d01-"+UUID.randomUUID());r.setStatus("UNKNOWN");r.setRelatedEntityType("EXPORT");r.setRelatedEntityId(child.getId());r.setCancelRequested("preserved");r.setErrorSummary("original");r=runs.saveAndFlush(r);parentIds.add(r.getId());return r;
  }
  ScheduledJobRun resolve(ScheduledJobRun r,String outcome) { return service.resolve(ScheduledUnknownResolveIdentity.current(),r.getId(),1,outcome,"checked child"); }
  int audits(ScheduledJobRun r) {return jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE tenant_id=? AND target=? AND action='SCHED_MANUAL_RESOLVE'",Integer.class,tenant,"scheduled-job-run:"+r.getId());}
  @Test void successCommitsBeforeProxyReturnsAndDuplicateRejects() {
    var r=fixture("SUCCEEDED","APPROVED");
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    org.mockito.Mockito.doAnswer(invocation->{
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
      assertThat(TransactionSynchronizationManager.hasResource(dataSource)).isTrue();
      var connection=org.springframework.jdbc.datasource.DataSourceUtils.getConnection(dataSource);
      var entityConnection=entities.unwrap(org.hibernate.Session.class).doReturningWork(c->c);
      assertThat(entityConnection).isSameAs(connection);
      return invocation.callRealMethod();
    }).when(store).resolveExport(org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any());
    var result=service.resolve(ScheduledUnknownResolveIdentity.current(),r.getId(),1,"SUCCEEDED","核对  子任务");
    String detail=jdbc.queryForObject("SELECT detail FROM audit_logs WHERE action='SCHED_MANUAL_RESOLVE' AND target=?",String.class,"scheduled-job-run:"+r.getId());
    assertThat(detail).contains("核对  子任务").doesNotContain("\\u6838");
    assertThat(jdbc.queryForObject("SELECT operator FROM audit_logs WHERE action='SCHED_MANUAL_RESOLVE' AND target=?",String.class,"scheduled-job-run:"+r.getId())).isEqualTo("manual-d01");
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    assertThat(result.getStatus()).isEqualTo("SUCCEEDED");assertThat(result.getCancelRequested()).isEqualTo("preserved");assertThat(result.getFinishedAt()).isNotNull();assertThat(audits(r)).isEqualTo(1);
    assertThatThrownBy(()->resolve(r,"SUCCEEDED")).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,e->assertThat(e.reason().name()).isEqualTo("PARENT_NOT_UNKNOWN"));assertThat(audits(r)).isEqualTo(1);
  }
  @Test void activeAndMismatchNeverWrite() {
    var active=fixture("RUNNING","NOT_REQUIRED");var mismatch=fixture("FAILED","APPROVED");
    for(var r:List.of(active,mismatch)) {
      assertThatThrownBy(()->resolve(r,"SUCCEEDED")).isInstanceOf(ScheduledUnknownResolveException.class);
      assertThat(runs.findById(r.getId()).orElseThrow().getStatus()).isEqualTo("UNKNOWN");assertThat(audits(r)).isZero();
    }
  }
  @Test void realAuditInsertFailureRollsBackParentCas() {
    var control=fixture("SUCCEEDED","APPROVED");
    resolve(control,"SUCCEEDED");
    var controlAudit=jdbc.queryForList("SELECT * FROM audit_logs WHERE tenant_id=? AND target=?",tenant,"scheduled-job-run:"+control.getId());
    assertThat(controlAudit).hasSize(1);
    var r=fixture("FAILED","APPROVED");
    var childBefore=jdbc.queryForMap("SELECT * FROM export_jobs WHERE id=?",r.getRelatedEntityId());
    var casRows=new java.util.concurrent.atomic.AtomicInteger(-1);
    org.mockito.Mockito.doAnswer(invocation->{int rows=(int)invocation.callRealMethod();casRows.set(rows);return rows;})
        .when(store).resolveExport(org.mockito.ArgumentMatchers.eq(tenant),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.eq("FAILED"),org.mockito.ArgumentMatchers.any());
    try {
      jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT manual_d01_reject CHECK (NOT (tenant_id="+tenant+" AND target='scheduled-job-run:"+r.getId()+"' AND action='SCHED_MANUAL_RESOLVE'))");
      assertThatThrownBy(()->resolve(r,"FAILED"))
          .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
          .hasRootCauseInstanceOf(java.sql.SQLException.class)
          .rootCause().hasMessageContaining("23513").hasMessageContaining("insert into audit_logs");
      assertThat(casRows.get()).isEqualTo(1);
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      // Repository proxy opens a fresh read transaction after the failed REQUIRES_NEW has ended.
      var current=runs.findById(r.getId()).orElseThrow();
      assertThat(current.getStatus()).isEqualTo("UNKNOWN");assertThat(current.getErrorSummary()).isEqualTo(r.getErrorSummary());assertThat(current.getFinishedAt()).isEqualTo(r.getFinishedAt());assertThat(current.getCancelRequested()).isEqualTo(r.getCancelRequested());assertThat(audits(r)).isZero();
      assertThat(jdbc.queryForMap("SELECT * FROM export_jobs WHERE id=?",r.getRelatedEntityId())).isEqualTo(childBefore);
    } finally {
      jdbc.execute("ALTER TABLE audit_logs DROP CONSTRAINT IF EXISTS manual_d01_reject");
      org.mockito.Mockito.reset(store);
    }
    assertThat(jdbc.queryForList("SELECT * FROM audit_logs WHERE tenant_id=? AND target=?",tenant,"scheduled-job-run:"+control.getId())).isEqualTo(controlAudit);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.table_constraints WHERE constraint_name='MANUAL_D01_REJECT'",Integer.class)).isZero();
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"FAILED,APPROVED,FAILED","REJECTED,REJECTED,FAILED","REJECTED,EXPIRED,FAILED","EXPIRED,NOT_REQUIRED,FAILED","PENDING_APPROVAL,PENDING,CHILD_ACTIVE","PENDING,APPROVED,CHILD_ACTIVE","RUNNING,NOT_REQUIRED,CHILD_ACTIVE","SUCCEEDED,PENDING,CHILD_STATE_INCONSISTENT","bogus,APPROVED,CHILD_STATE_UNRECOGNIZED"})
  void matrix(String status,String approval,String expected) {
    var r=fixture(status,approval);
    if(expected.equals("FAILED")) { assertThat(resolve(r,"FAILED").getStatus()).isEqualTo(expected);assertThat(audits(r)).isEqualTo(1); }
    else { assertThatThrownBy(()->resolve(r,"FAILED")).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,e->assertThat(e.reason().name()).isEqualTo(expected));assertThat(audits(r)).isZero(); }
    assertThat(children.findById(r.getRelatedEntityId()).orElseThrow().getStatus()).isEqualTo(status);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"related_entity_type='export',ANCHOR_INVALID","related_entity_type='EXPORT ',ANCHOR_INVALID","related_entity_id=0,CHILD_ANCHOR_INVALID","related_entity_id=999999,CHILD_NOT_IN_TENANT","fencing_token=2,STALE_TOKEN","status='FAILED',PARENT_NOT_UNKNOWN"})
  void parentCorruption(String mutation,String expected){
    var r=fixture("FAILED","APPROVED");jdbc.update("UPDATE scheduled_job_runs SET "+mutation+" WHERE id=?",r.getId());
    assertThatThrownBy(()->resolve(r,"FAILED")).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,e->assertThat(e.reason().name()).isEqualTo(expected));assertThat(audits(r)).isZero();
  }

  @Test void cancellationCannotAddIntentAfterUnknownAndEarlierCancelWins() {
    var unknown=fixture("SUCCEEDED","APPROVED");
    assertThatThrownBy(()->protocol.cancelRun(tenant,unknown.getId(),"new intent","manual-d01")).isInstanceOf(com.gmweb.web.OperationConflictException.class);
    assertThat(resolve(unknown,"SUCCEEDED").getCancelRequested()).isEqualTo("preserved");
    var submitted=fixture("SUCCEEDED","APPROVED");jdbc.update("UPDATE scheduled_job_runs SET status='SUBMITTED' WHERE id=?",submitted.getId());
    protocol.cancelRun(tenant,submitted.getId(),"earlier cancel","manual-d01");
    assertThatThrownBy(()->resolve(submitted,"SUCCEEDED")).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,e->assertThat(e.reason().name()).isEqualTo("PARENT_NOT_UNKNOWN"));assertThat(audits(submitted)).isZero();
  }

  @Test void definitionChildAndMetadataRejections() {
    var r=fixture("FAILED","APPROVED");
    for(String type:List.of("COMMAND","export","EXPORT ","unknown")){
      jdbc.update("UPDATE scheduled_jobs SET task_type=? WHERE id=?",type,r.getJobId());
      assertThatThrownBy(()->resolve(r,"FAILED")).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,e->assertThat(e.reason().name()).isEqualTo("ANCHOR_INVALID"));
    }
    jdbc.update("UPDATE scheduled_jobs SET task_type='EXPORT' WHERE id=?",r.getJobId());
    jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
    jdbc.update("UPDATE scheduled_job_runs SET job_id=999999 WHERE id=?",r.getId());
    assertThatThrownBy(()->resolve(r,"FAILED")).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,e->assertThat(e.reason().name()).isEqualTo("JOB_MISSING"));
    jdbc.update("UPDATE scheduled_job_runs SET job_id=? WHERE id=?",r.getJobId(),r.getId());
    jdbc.execute("SET REFERENTIAL_INTEGRITY TRUE");
    jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
    jdbc.update("UPDATE export_jobs SET tenant_id=? WHERE id=?",tenant+100000,r.getRelatedEntityId());
    assertThatThrownBy(()->resolve(r,"FAILED")).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,e->assertThat(e.reason().name()).isEqualTo("CHILD_NOT_IN_TENANT"));
    jdbc.update("UPDATE export_jobs SET tenant_id=? WHERE id=?",tenant,r.getRelatedEntityId());
    jdbc.execute("SET REFERENTIAL_INTEGRITY TRUE");
    jdbc.execute("ALTER TABLE export_jobs ALTER COLUMN created_at DROP NOT NULL");
    try{jdbc.update("UPDATE export_jobs SET created_at=NULL WHERE id=?",r.getRelatedEntityId());assertThatThrownBy(()->resolve(r,"FAILED")).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,e->assertThat(e.reason().name()).isEqualTo("CHILD_METADATA_INVALID"));}
    finally{jdbc.update("UPDATE export_jobs SET created_at=CURRENT_TIMESTAMP WHERE id=?",r.getRelatedEntityId());jdbc.execute("ALTER TABLE export_jobs ALTER COLUMN created_at SET NOT NULL");}
    assertThatThrownBy(()->resolve(r,"CANCELLED")).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,e->assertThat(e.reason().name()).isEqualTo("OUTCOME_NOT_ALLOWED"));assertThat(audits(r)).isZero();
  }

  @Test void twoOperatorsHaveOneCommittedWinner() throws Exception {
    var r=fixture("FAILED","APPROVED");var locked=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);var entered=new java.util.concurrent.CountDownLatch(1);
    org.mockito.Mockito.doAnswer(invocation->{var result=invocation.callRealMethod();locked.countDown();if(!release.await(15,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("release timeout");return result;}).when(store).child(tenant,r.getRelatedEntityId());
    org.mockito.Mockito.doAnswer(invocation->{if(Thread.currentThread().getName().equals("manual-second"))entered.countDown();return invocation.callRealMethod();}).when(store).parent(tenant,r.getId(),true);
    var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
    java.util.function.Function<String,String> attempt=name->{Thread.currentThread().setName(name);TenantContext.set(tenant);var auth=new UsernamePasswordAuthenticationToken(name,null,List.of());auth.setDetails(tenant);SecurityContextHolder.getContext().setAuthentication(auth);try{return resolve(r,"FAILED").getStatus();}catch(ScheduledUnknownResolveException e){return e.reason().name();}finally{TenantContext.clear();SecurityContextHolder.clearContext();}};
    try{var a=pool.submit(()->attempt.apply("manual-first"));assertThat(locked.await(15,java.util.concurrent.TimeUnit.SECONDS)).isTrue();var b=pool.submit(()->attempt.apply("manual-second"));assertThat(entered.await(15,java.util.concurrent.TimeUnit.SECONDS)).isTrue();release.countDown();assertThat(a.get(15,java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("FAILED");assertThat(b.get(15,java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("PARENT_NOT_UNKNOWN");assertThat(audits(r)).isEqualTo(1);}
    finally{release.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(15,java.util.concurrent.TimeUnit.SECONDS)).isTrue();org.mockito.Mockito.reset(store);}
  }

}
