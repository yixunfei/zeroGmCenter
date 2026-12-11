package com.gmweb.queryexecution.approval.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * P-3 非致命启动与请求门禁（H20-EXPORT-APPROVAL-HTTP-DECISION-API / R1）。
 *
 * <p>TTL 非正时 Spring 仍启动；approve/reject 在触行前返回 503，任务行与审计不变；
 * pending/详情不经过裁决门禁，仍可读。该上下文本身即证明启动未 fail-fast。
 */
@AutoConfigureMockMvc
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:approval-decision-unavailable;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.platform.query.approval-approved-ttl-seconds=0",
      "app.platform.worker.fixed-delay-ms=3600000",
      "app.scheduler.enabled=false",
      "app.data-platform.worker.enabled=false"
    })
class ApprovalDecisionUnavailableMockMvcTest extends AbstractApprovalDecisionHttpTest {

  @Test
  void invalidTtlDisablesOnlyDecisionRoutesAndKeepsRowsUntouched() throws Exception {
    long job = pendingJob(OWNER);

    for (String path : List.of("/approve", "/reject")) {
      mvc.perform(postJson("/jobs/" + job + path, actorToken, body(FINGERPRINT)))
          .andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.success").value(false))
          .andExpect(jsonPath("$.error.code").value("APPROVAL_DECISION_UNAVAILABLE"))
          .andExpect(jsonPath("$.error.details").value("审批裁决当前不可用"))
          .andExpect(jsonPath("$.error.retryable").value(false))
          .andExpect(jsonPath("$.error.fields.outcome").value("UNAVAILABLE"))
          .andExpect(jsonPath("$.data").doesNotExist());
    }

    assertNoDecisionAudit(job);
    Map<String, Object> row =
        jdbc.queryForMap(
            "SELECT approval_state, approved_by, approved_at, approval_valid_until"
                + " FROM dataset_execution_jobs WHERE id=?",
            job);
    assertThat(row.get("approval_state")).isEqualTo("PENDING");
    assertThat(row.get("approved_by")).isNull();
    assertThat(row.get("approved_at")).isNull();
    assertThat(row.get("approval_valid_until")).isNull();

    mvc.perform(get(BASE + "/approvals/pending").header(AUTH, actorToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].id").value(job));
    mvc.perform(get(BASE + "/jobs/{id}", job).header(AUTH, actorToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.approval.state").value("PENDING"));
  }
}
