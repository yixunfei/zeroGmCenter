package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.queryexecution.ExportApprovalDecisionCommand.Verdict;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * P-3 批准 TTL 配置门禁（R5 §5.2/§13）：未显式配置正值即禁用裁决入口、失败关闭，
 * 禁止默认 24h、禁止 NULL 批准有效期；配置错误在触行前暴露为内核不可用。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:approval-decision-config;MODE=MySQL;DB_CLOSE_DELAY=-1",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.data-platform.worker.enabled=false"
    })
class ExportApprovalDecisionConfigDecisionTest {

  @Autowired ExportApprovalDecisionService service;
  @Autowired DatasetJobRepository jobs;
  @Autowired DataSource dataSource;

  private long pendingJob() {
    DatasetJob job = new DatasetJob();
    job.setTenantId(1L);
    job.setGameId(1L);
    job.setOwner("owner");
    job.setQuestionId(1L);
    job.setQuestionVersion(1L);
    job.setName("decision-config");
    job.setRequestKey(java.util.UUID.randomUUID().toString());
    job.setSpecJson("{}");
    job.setPolicyStamp("stamp");
    job.setStatus("QUEUED");
    job.setApprovalState(com.gmweb.queryexecution.approval.ApprovalState.PENDING);
    job.setApprovalFingerprint("0123456789abcdef".repeat(4));
    return jobs.saveAndFlush(job).getId();
  }

  @Test
  void unapprovedTtlConfigurationDisablesEntryWithoutRowTouch() {
    long id = pendingJob();
    assertThatThrownBy(() -> service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, "0123456789abcdef".repeat(4))))
        .isInstanceOf(ExportApprovalDecisionUnavailableException.class);
    DatasetJob read = jobs.findById(id).orElseThrow();
    assertThat(read.getApprovalState()).isEqualTo(com.gmweb.queryexecution.approval.ApprovalState.PENDING);
    assertThat(read.getApprovedBy()).isNull();
  }

  @Test
  void nonPositiveOrMalformedTtlValuesStayUnavailable() {
    for (String value : new String[] {"abc", "0", "-3600", " "}) {
      ExportApprovalDecisionService malformed =
          new ExportApprovalDecisionService(null, null, null, dataSource, value);
      assertThatThrownBy(() -> malformed.decide(new ExportApprovalDecisionCommand(1L, Verdict.APPROVE, "0123456789abcdef".repeat(4))))
          .as("ttl=[%s]", value)
          .isInstanceOf(ExportApprovalDecisionUnavailableException.class);
    }
  }
}
