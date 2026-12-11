package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.queryexecution.ExportApprovalDecisionCommand.Verdict;
import com.gmweb.queryexecution.ExportApprovalDecisionResult.Outcome;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * H20-DECISION-CORE-JPA-STALE-01 反例（真实 Spring 事务，H2）：
 *
 * <p>外层调用方先以 JPA 加载托管 DatasetJob，随后调用裁决内核（REQUIRED 加入同一事务），
 * 内核经 JdbcTemplate 原生 CAS 改行后，外层继续修改该托管对象的无关字段并随事务提交 flush。
 * 断言：外层事务最终提交后，数据库 CAS 结果不被旧快照写回（approve→APPROVED、
 * reject→REJECTED/FAILED），且调用方的无关修改（name）不被丢弃——证明持久化上下文
 * 同步方案既不让旧字段覆盖裁决，也不静默清除调用方待提交修改。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:approval-decision-stale;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.platform.query.approval-approved-ttl-seconds=3600",
      "app.data-platform.worker.enabled=false"
    })
class ExportApprovalDecisionStalePersistenceTest extends AbstractExportApprovalDecisionTest {

  private static final String APPROVER = "stale-approver";
  private static final String UNRELATED_NAME = "unrelated-outer-transaction-change";

  @Autowired PlatformTransactionManager transactionManager;

  private void registerActors() {
    registerUser(APPROVER, "ADMIN", 1L);
    registerUser("stale-owner", "ADMIN", 1L);
  }

  @Test
  void approveCasSurvivesOuterManagedEntityFlushAndKeepsCallerChanges() {
    registerActors();
    long id = newPendingJob("stale-owner", null);
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              DatasetJob managed = jobs.findById(id).orElseThrow();
              login(APPROVER, 1L);
              assertThat(
                      service.decide(
                              new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT))
                          .outcome())
                  .isEqualTo(Outcome.APPROVED);
              managed.setName(UNRELATED_NAME);
            });
    assertThat(jdbc.queryForObject(
            "SELECT approval_state FROM dataset_execution_jobs WHERE id=?", String.class, id))
        .as("外层提交后批准结果不得被托管实体旧快照写回")
        .isEqualTo("APPROVED");
    assertThat(jdbc.queryForObject("SELECT name FROM dataset_execution_jobs WHERE id=?", String.class, id))
        .as("调用方无关修改不得被同步方案丢弃")
        .isEqualTo(UNRELATED_NAME);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
    assertThat(decisionAuditTotal()).isEqualTo(1);
  }

  @Test
  void rejectCasSurvivesOuterManagedEntityFlushAndKeepsCallerChanges() {
    registerActors();
    long id = newPendingJob("stale-owner", null);
    setLeaseByDbClock(id);
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              DatasetJob managed = jobs.findById(id).orElseThrow();
              login(APPROVER, 1L);
              assertThat(
                      service.decide(
                              new ExportApprovalDecisionCommand(id, Verdict.REJECT, FINGERPRINT))
                          .outcome())
                  .isEqualTo(Outcome.REJECTED);
              managed.setName(UNRELATED_NAME);
            });
    assertThat(jdbc.queryForObject(
            "SELECT approval_state FROM dataset_execution_jobs WHERE id=?", String.class, id))
        .isEqualTo("REJECTED");
    assertThat(jdbc.queryForObject("SELECT status FROM dataset_execution_jobs WHERE id=?", String.class, id))
        .isEqualTo("FAILED");
    assertThat(jdbc.queryForObject(
            "SELECT lease_token FROM dataset_execution_jobs WHERE id=?", String.class, id))
        .as("拒绝清租约不得被托管实体旧快照写回")
        .isNull();
    assertThat(jdbc.queryForObject(
            "SELECT pending_expires_at FROM dataset_execution_jobs WHERE id=?", String.class, id))
        .isNull();
    assertThat(jdbc.queryForObject("SELECT name FROM dataset_execution_jobs WHERE id=?", String.class, id))
        .isEqualTo(UNRELATED_NAME);
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", id)).isEqualTo(1);
    assertThat(decisionAuditTotal()).isEqualTo(1);
  }

  /**
   * H20-DECISION-CORE-JPA-STALE-01 对照（D03）：同一托管对象在调用 decide 前已有未提交的
   * 无关 name 修改。持久化上下文协调不得把调用方待提交修改丢掉：断言提交后 name 为调用方
   * 值、裁决字段（APPROVED/首次审批事实）与恰一条批准审计同时成立。
   */
  @Test
  void callerPendingNameChangeBeforeDecideIsPreservedAlongsideDecision() {
    registerActors();
    long id = newPendingJob("stale-owner", null);
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              DatasetJob managed = jobs.findById(id).orElseThrow();
              managed.setName(UNRELATED_NAME);
              login(APPROVER, 1L);
              assertThat(
                      service.decide(
                              new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT))
                          .outcome())
                  .isEqualTo(Outcome.APPROVED);
            });
    assertThat(jdbc.queryForObject(
            "SELECT approval_state FROM dataset_execution_jobs WHERE id=?", String.class, id))
        .as("裁决事实不得被调用方托管实体旧值覆盖")
        .isEqualTo("APPROVED");
    assertThat(jdbc.queryForObject("SELECT name FROM dataset_execution_jobs WHERE id=?", String.class, id))
        .as("decide 前已存在的调用方未提交修改不得被协调丢弃")
        .isEqualTo(UNRELATED_NAME);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
    assertThat(decisionAuditTotal()).isEqualTo(1);
  }
}
