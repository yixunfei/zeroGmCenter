package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.*;
import org.junit.jupiter.api.*;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;

class RunOnceEventFoundationTest {
  static String admin,user,password,schema,url; static boolean mysql;
  static SessionFactory factory; static StandardServiceRegistry registry;
  static JdbcTemplate jdbc; static RunOnceEventService service;
  static volatile int commitFault; static volatile boolean markerSeenBeforeAudit;
  @BeforeAll static void setup() throws Exception {
    String descriptor=System.getenv("EVENT_MARKER_MYSQL"); mysql=descriptor!=null;
    user="sa";password="";url="jdbc:h2:mem:event_marker;DB_CLOSE_DELAY=-1;MODE=MySQL";
    if(mysql){
      var d=new ObjectMapper().readTree(Files.readString(Path.of(descriptor)));
      admin=d.path("url").asText();user=d.path("username").asText();
      password=Files.readString(Path.of(d.path("passwordFile").asText())).trim();
      schema="H20_EVENT_"+Long.toUnsignedString(System.nanoTime(),36);
      try(var c=DriverManager.getConnection(admin,user,password);var s=c.createStatement()){
        s.execute("CREATE SCHEMA `"+schema+"`");
        System.out.println("DATABASE "+c.getMetaData().getDatabaseProductVersion()+" DRIVER "+c.getMetaData().getDriverVersion());
      }
      url=admin.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$","$1/"+schema+"$2");
    }
    var ds=new DriverManagerDataSource(url,user,password){
      @Override public Connection getConnection() throws SQLException {
        var c=super.getConnection();
        return (Connection)java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class[]{Connection.class},(p,m,a)->{
          if(m.getName().equals("commit") && commitFault==1){commitFault=0;c.rollback();throw new SQLTransientConnectionException("controlled rollback");}
          try {var result=m.invoke(c,a);
            if(m.getName().equals("commit") && commitFault==2){commitFault=0;throw new SQLTransientConnectionException("controlled lost acknowledgement");}
            return result;
          }catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
        });
      }
    };
    jdbc=new JdbcTemplate(ds);
    registry=new StandardServiceRegistryBuilder().applySetting("hibernate.connection.datasource",ds).applySetting("hibernate.hbm2ddl.auto","create").applySetting("hibernate.physical_naming_strategy","org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy").build();
    factory=new MetadataSources(registry).addAnnotatedClass(AuditLog.class).addAnnotatedClass(ScheduledRunOnceEvent.class).buildMetadata().buildSessionFactory();
    jdbc.execute("DROP TABLE scheduled_run_once_events");
    jdbc.execute("CREATE TABLE tenants(id BIGINT PRIMARY KEY)");jdbc.update("INSERT INTO tenants VALUES (71),(72)");
    for(String sql:Files.readString(Path.of("src/main/resources/db/vendor/"+(mysql?"mysql":"h2")+"/V50__scheduled_run_once_events.sql")).replaceAll("(?m)--.*$","").split(";"))if(!sql.isBlank())jdbc.execute(sql);
    var em=SharedEntityManagerCreator.createSharedEntityManager(factory);
    var tx=new JpaTransactionManager(factory);tx.setDataSource(ds);tx.setJpaDialect(new HibernateJpaDialect());tx.afterPropertiesSet();
    var repos=new JpaRepositoryFactory(em);
    repos.addRepositoryProxyPostProcessor((proxy, info)->proxy.addAdvice(new org.springframework.dao.support.PersistenceExceptionTranslationInterceptor(new HibernateJpaDialect())));
    service=new RunOnceEventService(repos.getRepository(ScheduledRunOnceEventRepository.class),new AuditService(repos.getRepository(AuditLogRepository.class)) {
      @Override public AuditLog record(String operator,String action,String target,String detail){
        if(target.equals("scheduled-job-run:4")) markerSeenBeforeAudit=((Number)em.createNativeQuery("SELECT COUNT(*) FROM scheduled_run_once_events WHERE tenant_id=71 AND run_id=4").getSingleResult()).longValue()==1;
        return super.record(operator,action,target,detail);
      }
    },tx);
  }
  @AfterAll static void cleanup() throws Exception {
    if(factory!=null)factory.close();if(registry!=null)StandardServiceRegistryBuilder.destroy(registry);
    if(mysql && schema!=null)try(var c=DriverManager.getConnection(admin,user,password);var s=c.createStatement()){
      s.execute("DROP SCHEMA `"+schema+"`");
      try(var r=s.executeQuery("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='"+schema+"'")){r.next();assertThat(r.getInt(1)).isZero();}
      System.out.println("CLEANUP absent=true");
    }
  }
  @BeforeEach void clear(){jdbc.update("DELETE FROM scheduled_run_once_events");jdbc.update("DELETE FROM audit_logs");commitFault=0;markerSeenBeforeAudit=false;}
  LegacyApprovalEvent event(long tenant,long run){return new LegacyApprovalEvent(tenant,1,run,2L,LegacyApprovalEvent.Kind.APPROVAL_PENDING,LegacyApprovalEvent.Outcome.PENDING,LegacyApprovalEvent.Parent.SUBMITTED,LegacyApprovalEvent.Child.PENDING_APPROVAL,LegacyApprovalEvent.Approval.PENDING,false,Instant.now(),LegacyApprovalEvent.Entry.ITEM,LegacyApprovalEvent.DispatchPlan.NO_RECIPIENT);}
  long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
  @Test void firstDuplicateIsolationAndContext(){
    TenantContext.set(999L);TenantContext.setGame(888L);TenantContext.setZone(777L);TenantContext.setActor("stale");TenantContext.setTrace("stale");
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("stale-principal",null,List.of()));
    var snapshot=TenantContext.snapshot();var security=org.springframework.security.core.context.SecurityContextHolder.getContext();
    try{
      assertThat(service.claim(event(71,1),null,null)).isTrue();assertThat(service.claim(event(71,1),null,null)).isFalse();
      assertThat(service.claim(event(72,1),null,null)).isTrue();
      assertThat(TenantContext.snapshot()).isEqualTo(snapshot);assertThat(org.springframework.security.core.context.SecurityContextHolder.getContext()).isSameAs(security);
      assertThat(jdbc.queryForList("SELECT tenant_id FROM audit_logs",Long.class)).containsExactlyInAnyOrder(71L,72L);
      assertThat(jdbc.queryForList("SELECT game_id FROM audit_logs")).allSatisfy(row->assertThat(row.get("game_id")).isNull());
    }finally{TenantContext.clear();org.springframework.security.core.context.SecurityContextHolder.clearContext();}
  }
  @Test void concurrentSingleWinner() throws Exception {
    var pool=Executors.newFixedThreadPool(2);var gate=new CyclicBarrier(2);
    try{Callable<Boolean> call=()->{gate.await(10,TimeUnit.SECONDS);return service.claim(event(71,3),null,null);};
      var a=pool.submit(call);var b=pool.submit(call);assertThat(List.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS))).containsExactlyInAnyOrder(true,false);
      assertThat(count("scheduled_run_once_events")).isOne();assertThat(count("audit_logs")).isOne();
    }finally{pool.shutdownNow();assertThat(pool.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}
  }
  @Test void auditInsertFailureRollsBackMarker(){
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT event_test_check CHECK (NOT (tenant_id=71 AND action='APPROVAL_PENDING' AND target='scheduled-job-run:4'))");
    try{
      assertThatThrownBy(()->service.claim(event(71,4),null,null)).isInstanceOf(RuntimeException.class);
      assertThat(markerSeenBeforeAudit).isTrue();
      assertThat(count("scheduled_run_once_events")).isZero();assertThat(count("audit_logs")).isZero();
      assertThat(service.claim(event(71,5),null,null)).isTrue();
    }finally{jdbc.execute("ALTER TABLE audit_logs DROP CONSTRAINT event_test_check");}
  }
  @Test void existingMarkerDoesNotHideOtherConstraint(){
    assertThat(service.claim(event(71,6),null,null)).isTrue();
    if(mysql){
      jdbc.execute("CREATE TABLE event_test_gate (id INT PRIMARY KEY)");jdbc.update("INSERT INTO event_test_gate VALUES (1)");
      jdbc.execute("CREATE TRIGGER event_test_other BEFORE INSERT ON scheduled_run_once_events FOR EACH ROW BEGIN IF NEW.tenant_id=71 AND NEW.run_id=6 THEN INSERT INTO event_test_gate VALUES (1); END IF; END");
      try {assertThatThrownBy(()->service.claim(event(71,6),null,null)).isInstanceOf(RuntimeException.class);}
      finally{jdbc.execute("DROP TRIGGER event_test_other");jdbc.execute("DROP TABLE event_test_gate");}
    }
    // FK on a distinct tenant is reachable before audit and must propagate despite other markers.
    assertThatThrownBy(()->service.claim(event(73,6),null,null)).isInstanceOf(RuntimeException.class);
    assertThat(count("scheduled_run_once_events")).isOne();
  }
  @Test void commitFailuresNeverOpenCallerGate(){
    var network=new AtomicInteger();
    for(int fault:List.of(1,2)){
      commitFault=fault;long run=10+fault;
      assertThatThrownBy(()->{if(service.claim(event(71,run),null,null))network.incrementAndGet();}).isInstanceOf(RuntimeException.class);
      assertThat(network).hasValue(0);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_run_once_events WHERE run_id=?",Long.class,run)).isEqualTo(fault==1?0:1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE target=?",Long.class,"scheduled-job-run:"+run)).isEqualTo(fault==1?0:1);
    }
  }
  @Test void sixActionsAndLegacyActionsRemainIndependent(){
    var base=event(71,30);
    for(var kind:LegacyApprovalEvent.Kind.values()){
      var value=new LegacyApprovalEvent(71,1,30,2L,kind,base.committedOutcome(),base.parentStatus(),base.childStatus(),base.approvalState(),false,base.observedAt(),base.entry(),base.dispatchPlan());
      assertThat(service.claim(value,null,null)).isTrue();
    }
    TenantContext.set(71L);
    try{for(String action:List.of("SCHED_EXPORT_WAIT_NOTICE","SCHED_EXPORT_WAIT_ESCALATED"))assertThat(service.claim(71,30,action,"legacy fixture")).isTrue();}
    finally{TenantContext.clear();}
    assertThat(count("scheduled_run_once_events")).isEqualTo(8);assertThat(count("audit_logs")).isEqualTo(8);
  }
  @Test void invalidValuesWriteNothingAndPayloadHasStructuralBound(){
    assertThatThrownBy(()->event(0,1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->service.claim(event(71,1),-1L,null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->new LegacyApprovalEvent(71,1,1,null,LegacyApprovalEvent.Kind.APPROVAL_PENDING,LegacyApprovalEvent.Outcome.PENDING,LegacyApprovalEvent.Parent.SUBMITTED,LegacyApprovalEvent.Child.PENDING_APPROVAL,LegacyApprovalEvent.Approval.PENDING,false,Instant.now(),LegacyApprovalEvent.Entry.ITEM,LegacyApprovalEvent.DispatchPlan.READY)).isInstanceOf(IllegalArgumentException.class);
    // No free text: even maximal ids, Instant and longest enum/path values fit the audit column.
    var maximum=new LegacyApprovalEvent(Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE,LegacyApprovalEvent.Kind.LATE_CHILD_TERMINAL,LegacyApprovalEvent.Outcome.SUCCEEDED,LegacyApprovalEvent.Parent.CANCELLED_WITH_CHILD,LegacyApprovalEvent.Child.PENDING_APPROVAL,LegacyApprovalEvent.Approval.NOT_REQUIRED,true,Instant.MAX,LegacyApprovalEvent.Entry.RUN_APPROVAL,LegacyApprovalEvent.DispatchPlan.NO_RECIPIENT);
    assertThat(maximum.auditJson().length()).isLessThan(2000);
    assertThat(maximum.readEntry()).startsWith("/api/scheduled-jobs/");
    assertThat(count("scheduled_run_once_events")).isZero();assertThat(count("audit_logs")).isZero();
  }

}
