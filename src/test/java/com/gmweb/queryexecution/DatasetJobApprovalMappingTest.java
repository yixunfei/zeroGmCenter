package com.gmweb.queryexecution;

import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.repo.ExportJobApprovalSql;
import com.gmweb.repo.ExportJobApprovalStore;
import com.gmweb.service.LegacyExportApprovalValidityConfig;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DatasetJob 审批持久化基础字段的纯读写映射（R5 §10.2）。不改业务状态转换；
 * 历史 NULL 行不补值；64 位 hex 指纹约束由数据库 CHECK 真实断言，不做字符串替换绕过。
 */
@DataJpaTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:approval-mapping;MODE=MySQL;DB_CLOSE_DELAY=-1",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none"
    })
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ExportJobApprovalStore.class, ExportJobApprovalSql.class, LegacyExportApprovalValidityConfig.class})
class DatasetJobApprovalMappingTest {

  private static final String FINGERPRINT = "0123456789abcdef".repeat(4);

  @Autowired DatasetJobRepository jobs;
  @Autowired JdbcTemplate jdbc;
  @Autowired TestEntityManager entities;

  private DatasetJob newJob() {
    DatasetJob job = new DatasetJob();
    job.setTenantId(1L);
    job.setGameId(1L);
    job.setOwner("owner");
    job.setQuestionId(1L);
    job.setQuestionVersion(1L);
    job.setName("approval-mapping");
    job.setRequestKey(UUID.randomUUID().toString());
    job.setSpecJson("{}");
    job.setPolicyStamp("stamp");
    return job;
  }

  @Test
  void fullApprovalRecordRoundTripsWithExecutionStatus() {
    Instant pendingUntil = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);
    Instant approvedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Instant validUntil = approvedAt.plusSeconds(7200);
    DatasetJob job = newJob();
    job.setStatus("QUEUED");
    job.setApprovalState(ApprovalState.APPROVED);
    job.setApprovalFingerprint(FINGERPRINT);
    job.setApprovalRulesVersion("rules-v1");
    job.setAllowedMaxRows(1000L);
    job.setAllowedMaxBytes(4_000_000_000L);
    job.setFormat("CSV");
    job.setPendingExpiresAt(pendingUntil);
    job.setApprovedBy("approver");
    job.setApprovedAt(approvedAt);
    job.setApprovalValidUntil(validUntil);
    long id = jobs.saveAndFlush(job).getId();
    entities.clear();

    DatasetJob read = jobs.findById(id).orElseThrow();
    assertThat(read.getStatus()).isEqualTo("QUEUED");
    assertThat(read.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(read.getApprovalFingerprint()).isEqualTo(FINGERPRINT);
    assertThat(read.getApprovalFingerprint()).hasSize(64).matches("^[0-9a-f]{64}$");
    assertThat(read.getApprovalRulesVersion()).isEqualTo("rules-v1");
    assertThat(read.getAllowedMaxRows()).isEqualTo(1000L);
    assertThat(read.getAllowedMaxBytes()).isEqualTo(4_000_000_000L);
    assertThat(read.getFormat()).isEqualTo("CSV");
    assertThat(read.getPendingExpiresAt()).isEqualTo(pendingUntil);
    assertThat(read.getApprovedBy()).isEqualTo("approver");
    assertThat(read.getApprovedAt()).isEqualTo(approvedAt);
    assertThat(read.getApprovalValidUntil()).isEqualTo(validUntil);
  }

  @Test
  void historicalNullRowsStayNullWithoutBackfill() {
    jdbc.update(
        "INSERT INTO dataset_execution_jobs"
            + " (tenant_id, game_id, owner, question_id, question_version, name, request_key,"
            + " spec_json, policy_stamp, status, approval_state, created_at)"
            + " VALUES (1, 1, 'owner', 1, 1, 'legacy', ?, '{}', 'stamp', 'SUCCEEDED', 'NOT_REQUIRED', CURRENT_TIMESTAMP)",
        UUID.randomUUID().toString());
    DatasetJob read = jobs.findAll().stream().filter(j -> "legacy".equals(j.getName())).findFirst().orElseThrow();
    assertThat(read.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(read.getApprovalState()).isEqualTo(ApprovalState.NOT_REQUIRED);
    assertThat(read.getApprovalFingerprint()).isNull();
    assertThat(read.getApprovalRulesVersion()).isNull();
    assertThat(read.getAllowedMaxRows()).isNull();
    assertThat(read.getAllowedMaxBytes()).isNull();
    assertThat(read.getFormat()).isNull();
    assertThat(read.getPendingExpiresAt()).isNull();
    assertThat(read.getApprovedBy()).isNull();
    assertThat(read.getApprovedAt()).isNull();
    assertThat(read.getApprovalValidUntil()).isNull();
  }

  @Test
  void newEntityLeavesApprovalFactsNullUntilAdmissionWritesThem() {
    DatasetJob saved = jobs.saveAndFlush(newJob());
    entities.clear();
    DatasetJob read = jobs.findById(saved.getId()).orElseThrow();
    assertThat(read.getStatus()).isEqualTo("QUEUED");
    assertThat(read.getApprovalState()).isNull();
    assertThat(read.getApprovalFingerprint()).isNull();
    assertThat(read.getApprovalRulesVersion()).isNull();
    assertThat(read.getAllowedMaxRows()).isNull();
    assertThat(read.getAllowedMaxBytes()).isNull();
    assertThat(read.getFormat()).isNull();
    assertThat(read.getPendingExpiresAt()).isNull();
    assertThat(read.getApprovedBy()).isNull();
    assertThat(read.getApprovedAt()).isNull();
    assertThat(read.getApprovalValidUntil()).isNull();
  }

  @Test
  void fingerprintConstraintAcceptsNullAndFullLowercaseHex() {
    DatasetJob nullFingerprint = jobs.saveAndFlush(newJob());
    assertThat(nullFingerprint.getApprovalFingerprint()).isNull();
    DatasetJob job = newJob();
    job.setApprovalFingerprint(FINGERPRINT);
    assertThat(jobs.saveAndFlush(job).getApprovalFingerprint()).isEqualTo(FINGERPRINT);
  }

  @Test
  void fingerprintConstraintRejectsWrongLengthWrongCaseAndNonHex() {
    assertFingerprintRejected("0".repeat(63));
    assertFingerprintRejected("0".repeat(65));
    assertFingerprintRejected("");
    assertFingerprintRejected("0123456789ABCDEF".repeat(4));
    assertFingerprintRejected("g123456789abcdef".repeat(4));
    assertFingerprintRejected("0123 56789abcdef".repeat(4));
  }

  private void assertFingerprintRejected(String fingerprint) {
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "INSERT INTO dataset_execution_jobs"
                        + " (tenant_id, game_id, owner, question_id, question_version, name, request_key,"
                        + " spec_json, policy_stamp, status, approval_fingerprint, created_at)"
                        + " VALUES (1, 1, 'owner', 1, 1, 'bad-fingerprint', ?, '{}', 'stamp', 'QUEUED', ?, CURRENT_TIMESTAMP)",
                    UUID.randomUUID().toString(),
                    fingerprint))
        .as("fingerprint rejected: [%s]", fingerprint)
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void approvalStateConstraintRejectsUnknownValues() {
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "INSERT INTO dataset_execution_jobs"
                        + " (tenant_id, game_id, owner, question_id, question_version, name, request_key,"
                        + " spec_json, policy_stamp, status, approval_state, created_at)"
                        + " VALUES (1, 1, 'owner', 1, 1, 'bad-state', ?, '{}', 'stamp', 'QUEUED', 'WAIVED', CURRENT_TIMESTAMP)",
                    UUID.randomUUID().toString()))
        .isInstanceOf(DataIntegrityViolationException.class);
  }
}
