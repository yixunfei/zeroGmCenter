package com.gmweb.repo;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ExportJob;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.lang.reflect.*;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Real Connector/J, unique disposable schema; no business workers or credentials in output. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class LegacyExportApprovalReadStoreMysqlTest {
  static String adminUrl,user,password,schema,url;
  static SessionFactory factory;
  static org.hibernate.boot.registry.StandardServiceRegistry registry;
  @BeforeAll static void setup() throws Exception {
    String descriptor=System.getenv("GM_PLATFORM_MYSQL");
    assertThat(descriptor).as("verified MySQL descriptor is required; absence is not a skip").isNotBlank();
    var d=new ObjectMapper().readTree(Files.readString(Path.of(descriptor)));
    adminUrl=d.path("url").asText(); user=d.path("username").asText();
    password=Files.readString(Path.of(d.path("passwordFile").asText())).trim();
    schema="H20_READ_D02_"+Long.toUnsignedString(System.nanoTime(),36);
    try(var c=DriverManager.getConnection(adminUrl,user,password);var s=c.createStatement()) {
      s.execute("CREATE SCHEMA `"+schema+"` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
      System.out.println("MYSQL server="+c.getMetaData().getDatabaseProductVersion()+" driver="+c.getMetaData().getDriverVersion()+" JVM="+ZoneId.systemDefault()+" schema="+schema);
    }
    url=adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/"+schema+"$2")
        + (adminUrl.contains("?") ? "&" : "?")
        + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=false";
    registry=new StandardServiceRegistryBuilder().applySetting("hibernate.connection.url",url)
      .applySetting("hibernate.connection.username",user).applySetting("hibernate.connection.password",password)
      .applySetting("hibernate.hbm2ddl.auto","create").build();
    factory=new MetadataSources(registry).addAnnotatedClass(ExportJob.class).buildMetadata().buildSessionFactory();
    try(var c=DriverManager.getConnection(url,user,password);var s=c.createStatement()) {
      // V26/V54/V55 storage types; nullable status/state permit corruption contrast rows.
      s.execute("ALTER TABLE export_jobs MODIFY created_at TIMESTAMP(6) NULL, MODIFY approval_decided_at TIMESTAMP(6) NULL, MODIFY approval_valid_until TIMESTAMP(6) NULL, MODIFY status VARCHAR(30) NULL, MODIFY approval_state VARCHAR(30) NULL");
      s.execute("CREATE TABLE scheduled_jobs(id BIGINT PRIMARY KEY,tenant_id BIGINT,task_type VARCHAR(30))");
      s.execute("CREATE TABLE scheduled_job_runs(id BIGINT PRIMARY KEY,tenant_id BIGINT,job_id BIGINT,status VARCHAR(30),related_entity_type VARCHAR(30),related_entity_id BIGINT)");
      try(var r=s.executeQuery("SELECT column_name,collation_name FROM information_schema.columns WHERE table_schema='"+schema+"' AND column_name IN ('status','approval_state','requested_by','related_entity_type')")) {
        while(r.next()) System.out.println("COLLATION "+r.getString(1)+"="+r.getString(2));
      }
    }
  }
  @AfterAll static void cleanup() throws Exception {
    if(factory!=null) factory.close(); if(registry!=null) StandardServiceRegistryBuilder.destroy(registry);
    if(schema==null) return;
    try(var c=DriverManager.getConnection(adminUrl,user,password);var s=c.createStatement()) {
      s.execute("DROP SCHEMA `"+schema+"`");
      try(var r=s.executeQuery("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='"+schema+"'")) {r.next();assertThat(r.getInt(1)).isZero();}
      System.out.println("CLEANUP schema="+schema+" absent=true");
    }
  }
  JdbcTemplate jdbc(Connection c) {return new JdbcTemplate(new SingleConnectionDataSource(c,true));}
  void exp(JdbcTemplate j,long id,long tenant,String status,String state,String by) {
    j.update("INSERT INTO export_jobs(id,tenant_id,query_key,format,row_count,download_count,updated_at,status,approval_state,requested_by) VALUES(?,?,'q','CSV',0,0,CURRENT_TIMESTAMP,?,?,?)",id,tenant,status,state,by);
  }
  @BeforeEach void clear() throws Exception {
    try(var c=DriverManager.getConnection(url,user,password)) {var j=jdbc(c);j.update("DELETE FROM export_jobs");j.update("DELETE FROM scheduled_job_runs");j.update("DELETE FROM scheduled_jobs");}
  }
  @Test void pendingDialectAndRequesterCollation() throws Exception {
    try(var c=DriverManager.getConnection(url,user,password)) {
      var j=jdbc(c);var store=new LegacyExportApprovalReadStore(j,true);
      for(int i=1;i<=3;i++) exp(j,i,1,"PENDING_APPROVAL","PENDING",i==3?"Alice":"bob");
      exp(j,4,2,"PENDING_APPROVAL","PENDING","Alice");
      String[] bad={"pending_approval","PENDING_APPROVAL ",null,"SUCCEEDED"};
      for(int i=0;i<4;i++) exp(j,10+i,1,bad[i],"PENDING","Alice");
      String[] badState={"pending","PENDING ",null,"APPROVED"};
      for(int i=0;i<4;i++) exp(j,20+i,1,"PENDING_APPROVAL",badState[i],"Alice");
      assertThat(store.pendingPage(1,0,2,null,null)).extracting(LegacyExportApprovalReadStore.ExportRow::id).containsExactly(1L,2L);
      assertThat(store.pendingPage(1,1,101,null,null)).extracting(LegacyExportApprovalReadStore.ExportRow::id).containsExactly(2L,3L);
      var match=store.pendingPage(1,0,101,"alice",3L);
      assertThat(match).hasSize(1); assertThat(match.get(0).requestedBy()).isEqualTo("Alice").isNotEqualTo("alice");
      assertThat(store.pendingPage(1,0,101,"bob",3L)).isEmpty();
      assertThat(store.detail(1,4)).isEmpty();assertThat(store.scheduleChild(1,4)).isEmpty();
      System.out.println("PENDING exact axes excluded; keyset=[2,3]; limit+1=2; requester alice matches Alice in DB, Java owner equality=false");
    }
  }
  @Test void associationFactsAndJobConstraints() throws Exception {
    try(var c=DriverManager.getConnection(url,user,password)) {
      var j=jdbc(c);var store=new LegacyExportApprovalReadStore(j,true);
      j.update("INSERT INTO scheduled_jobs VALUES(10,1,'EXPORT'),(11,2,'EXPORT')");
      j.update("INSERT INTO scheduled_job_runs VALUES(1,1,10,'UNKNOWN','EXPORT',1),(2,1,10,'RUNNING','EXPORT',2),(3,1,10,'RUNNING','EXPORT',2),(4,2,11,'RUNNING','EXPORT',1),(5,1,11,'RUNNING','EXPORT',3),(6,1,999,'UNKNOWN','EXPORT',4),(7,1,10,'RUNNING','export',1),(8,1,10,'RUNNING','EXPORT ',1),(9,1,10,'RUNNING',NULL,1)");
      var a=store.associations(1,List.of(1L,2L,3L,4L,5L));
      assertThat(a.get(0).count()).isEqualTo(1);assertThat(a.get(0).anchorId()).isEqualTo(1);assertThat(a.get(0).run().status()).isEqualTo("UNKNOWN");
      assertThat(a.get(1).count()).isEqualTo(2);assertThat(a.get(1).anchorId()).isEqualTo(2);assertThat(a.get(1).run()).isNull();
      assertThat(a.get(2).run().foundJobId()).isNull();assertThat(a.get(3).run().foundJobId()).isNull();assertThat(a.get(4).count()).isZero();
      assertThat(store.runByJob(1,11,1)).isEmpty();assertThat(store.runByJob(2,10,1)).isEmpty();
      assertThat(store.runByJob(1,10,1).orElseThrow().foundJobId()).isEqualTo(10);
      assertThat(store.runByJob(1,10,7).orElseThrow().type()).isEqualTo("export");
      System.out.println("ASSOCIATIONS count=[1,2,1,1,0] anchors=[1,2,5,6,null]; foreign/missing job preserved");
    }
  }
  @Test void sameRowEntityProjectionAndDatabaseEpoch() {
    var soft=new org.assertj.core.api.SoftAssertions();
    for(String zone:List.of("+00:00","+08:00")) {
      try(var session=factory.openSession()) {
        var tx=session.beginTransaction();
        session.doWork(c -> {
          var j=jdbc(c); j.execute("SET time_zone='"+zone+"'");exp(j,1,1,"PENDING_APPROVAL","PENDING","a");
          j.update("UPDATE export_jobs SET created_at=FROM_UNIXTIME(1735787045.123456),approval_decided_at=FROM_UNIXTIME(1735787046.234567),approval_valid_until=FROM_UNIXTIME(1735787047.345678) WHERE id=1");
        });
        session.clear();var entity=session.find(ExportJob.class,1L);
        session.doWork(c -> {
          var j=jdbc(c); var store=new LegacyExportApprovalReadStore(j,true);
          var epochs=j.queryForMap("SELECT CONNECTION_ID() cid,@@session.time_zone zone,UNIX_TIMESTAMP(created_at) c,UNIX_TIMESTAMP(approval_decided_at) d,UNIX_TIMESTAMP(approval_valid_until) v FROM export_jobs WHERE id=1");
          System.out.println("EPOCH zone="+zone+" connectionTimeZone=UTC "+epochs);
          Instant created=Instant.parse("2025-01-02T03:04:05.123456Z"),decided=created.plusSeconds(1).plusNanos(111111000),valid=created.plusSeconds(2).plusNanos(222222000);
          assertThat(epochs.get("c").toString()).isEqualTo("1735787045.123456");assertThat(epochs.get("d").toString()).isEqualTo("1735787046.234567");assertThat(epochs.get("v").toString()).isEqualTo("1735787047.345678");
          soft.assertThat(entity.getCreatedAt()).isEqualTo(created);soft.assertThat(entity.getApprovalDecidedAt()).isEqualTo(decided);soft.assertThat(entity.getApprovalValidUntil()).isEqualTo(valid);
          for(var row:List.of(store.detail(1,1).orElseThrow(),store.pendingPage(1,0,2,null,null).get(0))) {soft.assertThat(row.createdAt()).isEqualTo(created);assertThat(row.approvalDecidedAt()).isEqualTo(decided);assertThat(row.approvalValidUntil()).isEqualTo(valid);}
          var child=store.scheduleChild(1,1).orElseThrow();soft.assertThat(child.createdAt()).isEqualTo(created);assertThat(child.approvalDecidedAt()).isEqualTo(decided);assertThat(child.approvalValidUntil()).isEqualTo(valid);
          j.update("UPDATE export_jobs SET approval_decided_at=NULL,approval_valid_until=NULL WHERE id=1");
        });
        session.clear();var empty=session.find(ExportJob.class,1L);assertThat(empty.getApprovalDecidedAt()).isNull();assertThat(empty.getApprovalValidUntil()).isNull();
        session.doWork(c -> {var store=new LegacyExportApprovalReadStore(jdbc(c),true);assertThat(store.detail(1,1).orElseThrow().approvalDecidedAt()).isNull();assertThat(store.pendingPage(1,0,2,null,null).get(0).approvalValidUntil()).isNull();assertThat(store.scheduleChild(1,1).orElseThrow().approvalDecidedAt()).isNull();});
        tx.rollback();
      }
    }
    soft.assertAll();
  }
  @Test void ordinaryPersistAndUpdateKeepCreatedDatabaseEpochAndOldApprovalProjection() throws Exception {
    for(int precision:List.of(6,0)) {
      try(var c=DriverManager.getConnection(url,user,password);var s=c.createStatement()) {
        s.execute("ALTER TABLE export_jobs MODIFY created_at TIMESTAMP("+precision+") NULL");
      }
      try {
        for(String zone:List.of("+00:00","+08:00")) {
          try(var session=factory.openSession()) {
            var tx=session.beginTransaction();
            session.doWork(c -> jdbc(c).execute("SET time_zone='"+zone+"'"));
            Instant input=Instant.parse(precision==6?"2025-01-02T03:04:05.123456Z":"2025-01-02T03:04:05Z");
            var job=new ExportJob();job.setTenantId(1L);job.setQueryKey("q");job.setRequestedBy("owner");
            job.setStatus("PENDING_APPROVAL");job.setApprovalState("PENDING");job.setCreatedAt(input);
            session.persist(job);session.flush();long id=job.getId();session.clear();
            var loaded=session.find(ExportJob.class,id);assertThat(loaded.getCreatedAt()).isEqualTo(input);
            session.doWork(c -> assertCreatedViews(c,id,input,zone,precision,"persist"));
            loaded.setRowCount(7);session.flush();session.clear();
            assertThat(session.find(ExportJob.class,id).getCreatedAt()).isEqualTo(input);
            session.doWork(c -> {
              assertCreatedViews(c,id,input,zone,precision,"update");
              var j=jdbc(c);
              var sql=new ExportJobApprovalSql(j,factory,new com.gmweb.service.LegacyExportApprovalValidityConfig(""));
              var old=new ExportJobApprovalStore(j,sql);
              assertThat(old.decide(1,id,"reviewer",true)).isEqualTo(1);
              assertThat(old.locked(1,id).orElseThrow().getCreatedAt()).isEqualTo(input);
              assertThat(j.queryForObject("SELECT UNIX_TIMESTAMP(created_at) FROM export_jobs WHERE id=?",java.math.BigDecimal.class,id))
                  .isEqualByComparingTo(java.math.BigDecimal.valueOf(input.getEpochSecond()).add(java.math.BigDecimal.valueOf(input.getNano(),9)));
              System.out.println("APPROVE created epoch unchanged zone="+zone+" precision="+precision);
            });
            session.clear();assertThat(session.find(ExportJob.class,id).getCreatedAt()).isEqualTo(input);
            tx.rollback();
          }
        }
      } finally {
        try(var c=DriverManager.getConnection(url,user,password);var s=c.createStatement()) {
          s.execute("ALTER TABLE export_jobs MODIFY created_at TIMESTAMP(6) NULL");
        }
      }
    }
  }

  void assertCreatedViews(Connection c,long id,Instant input,String zone,int precision,String phase) throws SQLException {
    var j=jdbc(c);var store=new LegacyExportApprovalReadStore(j,true);
    var epoch=j.queryForObject("SELECT UNIX_TIMESTAMP(created_at) FROM export_jobs WHERE id=?",java.math.BigDecimal.class,id);
    assertThat(epoch).isEqualByComparingTo(java.math.BigDecimal.valueOf(input.getEpochSecond()).add(java.math.BigDecimal.valueOf(input.getNano(),9)));
    var detail=store.detail(1,id).orElseThrow();var page=store.pendingPage(1,0,101,null,id).get(0);
    var child=store.scheduleChild(1,id).orElseThrow();
    assertThat(detail.createdAt()).isEqualTo(input);assertThat(page.createdAt()).isEqualTo(input);assertThat(child.createdAt()).isEqualTo(input);
    assertThat(detail.approvalDecidedAt()).isNull();assertThat(detail.approvalValidUntil()).isNull();
    var json=new ObjectMapper().findAndRegisterModules().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    try {
      for(Object view:List.of(detail,page,child)) assertThat(Instant.parse(json.readTree(json.writeValueAsString(view)).path("createdAt").asText())).isEqualTo(input);
    } catch(Exception e) {throw new AssertionError(e);}
    System.out.println("ORDINARY phase="+phase+" zone="+zone+" precision="+precision+" epoch="+epoch+" connection="+j.queryForObject("SELECT CONNECTION_ID()",Long.class));
  }

  /** Transparent observation forwards every operation to the actual JDBC objects. */
  static class Observation {
    int open,zoneQueries,projections; Connection physical;
    Object wrap(Object value,Class<?> api) {
      return Proxy.newProxyInstance(api.getClassLoader(),new Class<?>[]{api},(p,m,args)->{
        if(api==Connection.class && m.getName().equals("createStatement")) {assertThat(value).isSameAs(physical);assertThat(open).as("projection ResultSet closed before zone SQL").isZero();}
        if(api==Statement.class && m.getName().equals("executeQuery") && args[0].toString().contains("@@session.time_zone")) zoneQueries++;
        try {
          Object result=m.invoke(value,args);
          if(result instanceof PreparedStatement) {projections++;return wrap(result,PreparedStatement.class);}
          if(result instanceof Statement) return wrap(result,Statement.class);
          if(result instanceof ResultSet && api==PreparedStatement.class) {open++;return wrap(result,ResultSet.class);}
          if(api==ResultSet.class && m.getName().equals("close")) open--;
          return result;
        } catch(InvocationTargetException e) {throw e.getCause();}
      });
    }
  }
  @Test void actualBatchZoneQueriesAfterProjectionCloseOnSamePhysicalConnection() throws Exception {
    try(var c=DriverManager.getConnection(url,user,password)) {
      var j=jdbc(c);j.execute("SET time_zone='+08:00'");
      for(int count:List.of(0,1,100)) {
        j.update("DELETE FROM export_jobs");for(int i=1;i<=count;i++) exp(j,i,1,"PENDING_APPROVAL","PENDING","a");
        j.update("UPDATE export_jobs SET approval_decided_at=FROM_UNIXTIME(1735787046.234567),approval_valid_until=FROM_UNIXTIME(1735787047.345678)");
        for(String mode:List.of("approval","created-only","all-null")) {
          boolean nonNull=mode.equals("approval");
          if(!nonNull) j.update("UPDATE export_jobs SET approval_decided_at=NULL,approval_valid_until=NULL");
          j.update("UPDATE export_jobs SET created_at="+(mode.equals("created-only")?"FROM_UNIXTIME(1735787045.123456)":"NULL"));
          var o=new Observation();o.physical=c;
          var store=new LegacyExportApprovalReadStore(jdbc((Connection)o.wrap(c,Connection.class)),true);
          var rows=store.pendingPage(1,0,101,null,null);assertThat(rows).hasSize(count);
          for(var row:rows) {assertThat(row.approvalDecidedAt()).isEqualTo(nonNull?Instant.parse("2025-01-02T03:04:06.234567Z"):null);assertThat(row.approvalValidUntil()).isEqualTo(nonNull?Instant.parse("2025-01-02T03:04:07.345678Z"):null);}
          for(var row:rows) assertThat(row.createdAt()).isEqualTo(mode.equals("created-only")?Instant.parse("2025-01-02T03:04:05.123456Z"):null);
          assertThat(o.zoneQueries).isEqualTo(count>0&&!mode.equals("all-null")?1:0);assertThat(o.projections).isEqualTo(1);assertThat(o.open).isZero();
          System.out.println("BATCH rows="+count+" mode="+mode+" zoneQueries="+o.zoneQueries+" projectionQueries="+o.projections+" closed=true physicalConnection="+j.queryForObject("SELECT CONNECTION_ID()",Long.class));
        }
      }
    }
  }
}
