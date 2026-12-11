package com.gmweb.repo;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.gmweb.model.ExportJob;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class LegacyExportApprovalReadStoreH2Test {
  DriverManagerDataSource ds;
  ObservedJdbc jdbc;
  LegacyExportApprovalReadStore store;

  static class ObservedJdbc extends JdbcTemplate {
    int queries;
    int callbacks;
    @Override public <T> T execute(org.springframework.jdbc.core.ConnectionCallback<T> action) { callbacks++; return super.execute(action); }
    Runnable afterGroup;
    ObservedJdbc(DataSource ds) { super(ds); }
    @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
      queries++;
      List<T> rows = super.query(sql, mapper, args);
      if (sql.contains("GROUP BY") && afterGroup != null) { Runnable r = afterGroup; afterGroup = null; r.run(); }
      return rows;
    }
  }

  @BeforeEach void setup() {
    ds = new DriverManagerDataSource("jdbc:h2:mem:store" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    jdbc = new ObservedJdbc(ds);
    jdbc.execute("CREATE TABLE export_jobs (id BIGINT PRIMARY KEY,tenant_id BIGINT,requested_by VARCHAR(100),status VARCHAR(30),approval_state VARCHAR(30),created_at TIMESTAMP,approval_decided_at TIMESTAMP,approval_valid_until TIMESTAMP,query_json VARCHAR,object_key VARCHAR,download_token VARCHAR)");
    jdbc.execute("CREATE TABLE scheduled_jobs (id BIGINT PRIMARY KEY,tenant_id BIGINT,task_type VARCHAR(30))");
    jdbc.execute("CREATE TABLE scheduled_job_runs (id BIGINT PRIMARY KEY,tenant_id BIGINT,job_id BIGINT,status VARCHAR(30),related_entity_type VARCHAR(30),related_entity_id BIGINT)");
    jdbc.execute("CREATE TABLE audit_logs(id BIGINT PRIMARY KEY)");
    store = new LegacyExportApprovalReadStore(jdbc, false);
  }
  void exp(long id, long tenant, String status, String state, String by) {
    jdbc.update("INSERT INTO export_jobs(id,tenant_id,status,approval_state,requested_by,created_at) VALUES(?,?,?,?,?,TIMESTAMP '2025-01-02 03:04:05')", id, tenant, status, state, by);
  }
  void job(long id, long tenant, String type) { jdbc.update("INSERT INTO scheduled_jobs VALUES(?,?,?)", id, tenant, type); }
  void run(long id, long tenant, long job, String status, String type, Long child) {
    jdbc.update("INSERT INTO scheduled_job_runs VALUES(?,?,?,?,?,?)", id, tenant, job, status, type, child);
  }

  @Test void pendingPageIsExactBoundedAndTenantScoped() {
    exp(1,1,"PENDING_APPROVAL","PENDING","alice"); exp(2,1,"PENDING_APPROVAL","PENDING","bob");
    exp(3,1,"PENDING_APPROVAL","PENDING","alice"); exp(4,2,"PENDING_APPROVAL","PENDING","alice");
    exp(5,1,"PENDING","PENDING","alice"); exp(6,1,"SUCCEEDED","PENDING","alice");
    exp(7,1,"pending_approval","PENDING","alice"); exp(8,1,"PENDING_APPROVAL ","PENDING","alice");
    exp(9,1,"PENDING_APPROVAL","pending","alice"); exp(10,1,"PENDING_APPROVAL","PENDING ","alice");
    exp(11,1,null,"PENDING","alice"); exp(12,1,"PENDING_APPROVAL",null,"alice");
    assertThat(store.pendingPage(1,0,2,null,null)).extracting(LegacyExportApprovalReadStore.ExportRow::id).containsExactly(1L,2L);
    assertThat(store.pendingPage(1,1,101,null,null)).extracting(LegacyExportApprovalReadStore.ExportRow::id).containsExactly(2L,3L);
    assertThat(store.pendingPage(1,0,101,"alice",3L)).extracting(LegacyExportApprovalReadStore.ExportRow::id).containsExactly(3L);
    assertThat(store.pendingPage(1,0,101,"bob",3L)).isEmpty();
    assertThat(store.detail(1,4)).isEmpty().isEqualTo(store.detail(1,999));
    assertThat(store.scheduleChild(1,4)).isEmpty().isEqualTo(store.scheduleChild(1,999));
    assertThat(store.detail(1,1).orElseThrow().approvalDecidedAt()).isNull();
    jdbc.callbacks=0;
    assertThatThrownBy(() -> store.pendingPage(1,0,1,null,null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.pendingPage(0,0,2,null,null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.pendingPage(1,-1,2,null,null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.pendingPage(1,0,2," x",null)).isInstanceOf(IllegalArgumentException.class);
    assertThat(jdbc.callbacks).isZero();
  }

  @Test void associationFactsAndParentLookupPreserveCorruption() {
    job(10,1,"EXPORT"); job(11,2,"EXPORT"); job(12,1,null); job(13,1,"QUERY");
    run(1,1,10,"UNKNOWN","EXPORT",1L); run(2,1,10,"odd","EXPORT",2L); run(3,1,10,"RUNNING","EXPORT",2L);
    run(4,2,11,"RUNNING","EXPORT",1L); run(5,1,11,"RUNNING","EXPORT",3L);
    run(6,1,12,"RUNNING",null,null); run(7,1,13,"RUNNING","export",1L); run(8,1,10,"RUNNING","EXPORT ",1L);
    var rows = store.associations(1,List.of(1L,2L,3L,4L));
    assertThat(rows.get(0).count()).isEqualTo(1); assertThat(rows.get(0).run().status()).isEqualTo("UNKNOWN");
    assertThat(rows.get(1).count()).isEqualTo(2); assertThat(rows.get(1).run()).isNull();
    assertThat(rows.get(2).run().foundJobId()).isNull(); assertThat(rows.get(3).count()).isZero();
    assertThat(store.runByJob(1,11,1)).isEmpty(); assertThat(store.runById(2,1)).isEmpty();
    assertThat(store.runByJob(1,12,6).orElseThrow().taskType()).isNull();
    assertThat(store.runById(1,6).orElseThrow().childId()).isNull();
    assertThat(store.runById(1,7).orElseThrow().taskType()).isEqualTo("QUERY");
    assertThatThrownBy(() -> rows.add(rows.get(0))).isInstanceOf(UnsupportedOperationException.class);
  }

  @Test void associationBatchesAreBoundedAndNoticeChanges() {
    job(10,1,"EXPORT");
    for (long i=1;i<=100;i++) run(i,1,10,"UNKNOWN","EXPORT",i);
    jdbc.queries=0; assertThat(store.associations(1,List.of())).isEmpty(); assertThat(jdbc.queries).isZero();
    store.associations(1,List.of(1L)); assertThat(jdbc.queries).isEqualTo(2);
    jdbc.queries=0; var ids=java.util.stream.LongStream.rangeClosed(1,100).boxed().toList();
    assertThat(store.associations(1,ids)).hasSize(100); assertThat(jdbc.queries).isEqualTo(2);
    jdbc.queries=0;
    assertThatThrownBy(() -> store.associations(1,java.util.stream.LongStream.rangeClosed(1,101).boxed().toList())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.associations(1,Arrays.asList(1L,null))).isInstanceOf(IllegalArgumentException.class);
    assertThat(jdbc.queries).isZero();
    jdbc.afterGroup=() -> jdbc.update("UPDATE scheduled_job_runs SET related_entity_id=999 WHERE id=1");
    var changed=store.associations(1,List.of(1L)).get(0);
    assertThat(changed.count()).isEqualTo(1); assertThat(changed.anchorId()).isEqualTo(1L); assertThat(changed.run().childId()).isEqualTo(999L);
    jdbc.afterGroup=() -> jdbc.update("DELETE FROM scheduled_job_runs WHERE id=2");
    assertThat(store.associations(1,List.of(2L)).get(0).run()).isNull();
  }

  @Test void transactionIsReadOnlyAndSqlFailuresPropagate() {
    exp(1,1,"PENDING_APPROVAL","PENDING","a"); job(1,1,"EXPORT"); run(1,1,1,"UNKNOWN","EXPORT",1L);
    var before=List.of(jdbc.queryForObject("SELECT COUNT(*) FROM export_jobs",Integer.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_jobs",Integer.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_job_runs",Integer.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs",Integer.class));
    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds)); tx.setReadOnly(true);
    tx.executeWithoutResult(s -> {
      Connection owned=org.springframework.jdbc.datasource.DataSourceUtils.getConnection(ds);
      assertThat(store.detail(1,1)).isPresent(); assertThat(store.associations(1,List.of(1L))).hasSize(1);
      assertThat(org.springframework.jdbc.datasource.DataSourceUtils.getConnection(ds)).isSameAs(owned);
      try { assertThat(owned.isClosed()).isFalse(); } catch (SQLException failure) { throw new AssertionError(failure); }
    });
    assertThat(jdbc.queryForObject("SELECT status FROM export_jobs WHERE id=1",String.class)).isEqualTo("PENDING_APPROVAL");
    assertThat(jdbc.queryForObject("SELECT status FROM scheduled_job_runs WHERE id=1",String.class)).isEqualTo("UNKNOWN");
    assertThat(List.of(jdbc.queryForObject("SELECT COUNT(*) FROM export_jobs",Integer.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_jobs",Integer.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_job_runs",Integer.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs",Integer.class))).isEqualTo(before);
    jdbc.execute("DROP TABLE export_jobs");
    assertThatThrownBy(() -> store.detail(1,1)).isInstanceOf(DataAccessException.class);
  }

  @Test void h2EntityAndProjectionReadTheSameInstants() {
    String url="jdbc:h2:mem:entity"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1";
    var registry=new StandardServiceRegistryBuilder().applySetting("hibernate.connection.driver_class","org.h2.Driver")
        .applySetting("hibernate.connection.url",url).applySetting("hibernate.connection.username","sa")
        .applySetting("hibernate.hbm2ddl.auto","create-drop").build();
    try (var factory=new MetadataSources(registry).addAnnotatedClass(ExportJob.class).buildMetadata().buildSessionFactory()) {
      var item=new ExportJob(); item.setTenantId(1L); item.setQueryKey("q"); item.setStatus("PENDING_APPROVAL");
      item.setApprovalState("PENDING"); item.setCreatedAt(Instant.parse("2025-01-02T03:04:05Z"));
      item.setApprovalDecidedAt(Instant.parse("2025-01-02T05:04:05Z")); item.setApprovalValidUntil(null);
      try(var session=factory.openSession()) { var tx=session.beginTransaction(); session.persist(item); tx.commit(); }
      var localStore=new LegacyExportApprovalReadStore(new JdbcTemplate(new DriverManagerDataSource(url,"sa","")),false);
      try(var session=factory.openSession()) {
        var entity=session.find(ExportJob.class,item.getId()); var row=localStore.detail(1,item.getId()).orElseThrow();
        assertThat(row.createdAt()).isEqualTo(entity.getCreatedAt()); assertThat(row.approvalDecidedAt()).isEqualTo(entity.getApprovalDecidedAt());
        assertThat(row.approvalValidUntil()).isNull();
      }
    } finally { StandardServiceRegistryBuilder.destroy(registry); }
  }

  @Test void mysqlBatchDecodingUsesOneSessionQueryOnSameConnectionAndClosesResources() throws Exception {
    mysqlBatch(1, true, "+08:00", false);
    mysqlBatch(100, true, "+08:00", false);
    mysqlBatch(100, false, "+08:00", false);
    mysqlBatch(1, true, "America/New_York", true);
  }

  private void mysqlBatch(int count, boolean nonNull, String zone, boolean fail) throws Exception {
    DataSource dataSource=mock(DataSource.class); Connection connection=mock(Connection.class);
    PreparedStatement statement=mock(PreparedStatement.class); ResultSet rows=mock(ResultSet.class);
    Statement zoneStatement=mock(Statement.class); ResultSet zoneRows=mock(ResultSet.class);
    when(dataSource.getConnection()).thenReturn(connection);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    when(statement.executeQuery()).thenReturn(rows);
    AtomicInteger cursor=new AtomicInteger(); when(rows.next()).thenAnswer(x -> cursor.getAndIncrement()<count);
    when(rows.getLong("id")).thenAnswer(x -> (long)cursor.get());
    when(rows.getObject(eq("approval_decided_at"),eq(LocalDateTime.class)))
        .thenReturn(nonNull ? LocalDateTime.parse("2025-01-02T08:00:00") : null);
    when(rows.getObject(eq("approval_valid_until"),eq(LocalDateTime.class)))
        .thenReturn(nonNull ? LocalDateTime.parse("2025-01-02T09:00:00") : null);
    when(connection.createStatement()).thenReturn(zoneStatement);
    when(zoneStatement.executeQuery(anyString())).thenReturn(zoneRows);
    when(zoneRows.next()).thenReturn(true); when(zoneRows.getString(1)).thenReturn(zone);
    var reader=new LegacyExportApprovalReadStore(new JdbcTemplate(dataSource),true);
    if (fail) assertThatThrownBy(() -> reader.pendingPage(1,0,101,null,null)).isInstanceOf(DataAccessException.class);
    else {
      var result=reader.pendingPage(1,0,101,null,null);
      assertThat(result).hasSize(count);
      if (nonNull) { assertThat(result.get(0).approvalDecidedAt()).isEqualTo(Instant.parse("2025-01-02T00:00:00Z"));
        assertThat(result.get(0).approvalValidUntil()).isEqualTo(Instant.parse("2025-01-02T01:00:00Z")); }
      else assertThat(result.get(0).approvalDecidedAt()).isNull();
    }
    verify(rows).close(); verify(statement).close(); verify(connection).close();
    verify(connection, times(nonNull ? 1 : 0)).createStatement();
    if (nonNull) {
      var order=inOrder(rows,statement,connection,zoneStatement,zoneRows);
      order.verify(rows).close(); order.verify(statement).close(); order.verify(connection).createStatement();
      order.verify(zoneRows).close(); order.verify(zoneStatement).close();
    }
  }

  @Test void internalRecordFieldsAreWhitelistedAndNullCreatedTimeIsPreserved() {
    assertThat(Arrays.stream(LegacyExportApprovalReadStore.ExportRow.class.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName))
        .containsExactly("id","requestedBy","status","approvalState","createdAt","approvalDecidedAt","approvalValidUntil");
    assertThat(Arrays.stream(LegacyExportApprovalReadStore.ScheduleChildRow.class.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName))
        .containsExactly("id","status","approvalState","createdAt","approvalDecidedAt","approvalValidUntil");
    exp(1,1,"PENDING_APPROVAL","PENDING","a");
    jdbc.update("UPDATE export_jobs SET created_at=NULL WHERE id=1");
    assertThat(store.detail(1,1).orElseThrow().createdAt()).isNull();
    assertThat(store.scheduleChild(1,1).orElseThrow().createdAt()).isNull();
  }

  @Test void projectionFailureClosesResultStatementAndConnection() throws Exception {
    DataSource dataSource=mock(DataSource.class); Connection connection=mock(Connection.class);
    PreparedStatement statement=mock(PreparedStatement.class); ResultSet rows=mock(ResultSet.class);
    when(dataSource.getConnection()).thenReturn(connection); when(connection.prepareStatement(anyString())).thenReturn(statement);
    when(statement.executeQuery()).thenReturn(rows); when(rows.next()).thenReturn(true);
    when(rows.getObject("created_at",LocalDateTime.class)).thenThrow(new SQLException("failure"));
    var reader=new LegacyExportApprovalReadStore(new JdbcTemplate(dataSource),true);
    assertThatThrownBy(() -> reader.detail(1,1)).isInstanceOf(DataAccessException.class);
    verify(rows).close(); verify(statement).close(); verify(connection).close(); verify(connection,never()).createStatement();
  }
}
