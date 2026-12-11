package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.repo.ExportJobApprovalSql;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Isolated positive-TTL context so it cannot leak into the default-NULL H2 evidence. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-approval-expiry-config;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.platform.export.legacy.approval-validity-seconds=3600"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportApprovalDecisionConfigTest {
  @Autowired ExportJobApprovalSql sql;
  @Autowired JdbcTemplate jdbc;
  @MockBean org.springframework.scheduling.TaskScheduler taskScheduler;

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void decisionUsesSameStatementDbClockForValidity(boolean approve) {
    long id = insert();
    int rows = sql.decide(1L, id, "approver", approve);

    assertThat(rows).isEqualTo(1);
    var row = jdbc.queryForMap("SELECT status,approval_state,approval_decided_at,"
        + "approval_valid_until,approval_expired_at FROM export_jobs WHERE id=?", id);
    assertThat(row.get("APPROVAL_DECIDED_AT")).isNotNull();
    assertThat(row.get("APPROVAL_VALID_UNTIL")).isNotNull();
    assertThat(row.get("APPROVAL_EXPIRED_AT")).isNull();
    assertThat(row.get("STATUS")).isEqualTo(approve ? "PENDING" : "REJECTED");
    assertThat(row.get("APPROVAL_STATE")).isEqualTo(approve ? "APPROVED" : "REJECTED");
  }

  @Test
  void realStablePastAndFutureRowsExercisePositiveTtlDatabaseArithmetic() {
    long id = insert();
    assertThat(sql.decide(1L, id, "approver", true)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM export_jobs WHERE id=? AND "
        + sql.claimablePredicate("approval_valid_until"), Integer.class, id)).isEqualTo(1);
    jdbc.update("UPDATE export_jobs SET approval_valid_until="
        + "DATEADD('SECOND',-3600,approval_decided_at) WHERE id=?", id);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM export_jobs WHERE id=? AND "
        + sql.expiryDuePredicate("approval_valid_until"), Integer.class, id)).isEqualTo(1);
  }

  private long insert() {
    jdbc.update("INSERT INTO export_jobs(tenant_id,query_key,format,status,requested_by,"
        + "approval_state,created_at,updated_at) VALUES(1,'legacy','CSV','PENDING_APPROVAL',"
        + "'owner','PENDING',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))");
    return jdbc.queryForObject("SELECT MAX(id) FROM export_jobs", Long.class);
  }
}
