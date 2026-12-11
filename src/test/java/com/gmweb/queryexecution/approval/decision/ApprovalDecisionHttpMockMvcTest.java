package com.gmweb.queryexecution.approval.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Locale;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 审批裁决 HTTP 路由的 MockMvc/H2 定向组（H20-EXPORT-APPROVAL-HTTP-DECISION-API / R1）。
 *
 * <p>使用真实过滤器链（JWT/租户/URL 认证）、真实方法级 {@code export:approve}、真实
 * {@code ExportApprovalDecisionService} 与 H2 行；只断言 approve/reject 两个 POST 路由、
 * 严格请求边界、响应事实来源与错误映射，不重做 DECISION-CORE 的并发/MySQL 证据。
 */
@AutoConfigureMockMvc
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:approval-decision-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.platform.query.approval-approved-ttl-seconds=3600",
      "app.platform.worker.fixed-delay-ms=3600000",
      "app.scheduler.enabled=false",
      "app.data-platform.worker.enabled=false"
    })
class ApprovalDecisionHttpMockMvcTest extends AbstractApprovalDecisionHttpTest {

  @Test
  void unauthenticatedIs401BeforeMvcAndMissingPermissionIs403() throws Exception {
    long job = pendingJob(OWNER);

    mvc.perform(postJson("/jobs/" + job + "/approve", null, body(FINGERPRINT)))
        .andExpect(status().isUnauthorized());
    mvc.perform(postJson("/jobs/" + job + "/approve", null, "{"))
        .andExpect(status().isUnauthorized());
    assertNoDecisionAudit(job);

    mvc.perform(postJson("/jobs/" + job + "/approve", viewerToken, body(FINGERPRINT)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
        .andExpect(jsonPath("$.data").doesNotExist());
    assertNoDecisionAudit(job);
  }

  @Test
  void approveFirstDecisionReturnsSameRowProjectionAndOneAudit() throws Exception {
    long job = pendingJob(OWNER);

    String response =
        mvc.perform(
                postJson(
                        "/jobs/" + job + "/approve",
                        actorToken,
                        body(FINGERPRINT.toUpperCase(Locale.ROOT)))
                    .header(TRACE, "trace-first-approve"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.message").value("OK"))
            .andExpect(jsonPath("$.traceId").value("trace-first-approve"))
            .andExpect(jsonPath("$.error").doesNotExist())
            .andExpect(jsonPath("$.data.jobId").value(job))
            .andExpect(jsonPath("$.data.outcome").value("APPROVED"))
            .andExpect(jsonPath("$.data.firstDecision").value(true))
            .andExpect(jsonPath("$.data.status").value("QUEUED"))
            .andExpect(jsonPath("$.data.approvalState").value("APPROVED"))
            .andExpect(jsonPath("$.data.approvalFingerprint").value(FINGERPRINT))
            .andExpect(jsonPath("$.data.rulesVersion").value(RULES_VERSION))
            .andExpect(jsonPath("$.data.format").value("CSV"))
            .andExpect(jsonPath("$.data.allowedMaxRows").value(5000))
            .andExpect(jsonPath("$.data.allowedMaxBytes").value(4_000_000))
            .andExpect(jsonPath("$.data.decidedBy").value(ACTOR))
            .andExpect(jsonPath("$.data.decidedAt").isNotEmpty())
            .andExpect(jsonPath("$.data.approvalValidUntil").isNotEmpty())
            .andExpect(jsonPath("$.data.factsComplete").value(true))
            .andExpect(jsonPath("$.data.factsWarnings", hasSize(0)))
            .andExpect(jsonPath("$.data.reason").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(response).doesNotContain("specJson", "approvalSummaryJson");
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", job)).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", job)).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT pending_expires_at FROM dataset_execution_jobs WHERE id=?",
                Object.class,
                job))
        .isNull();
    assertThat(
            jdbc.queryForObject(
                "SELECT approved_by FROM dataset_execution_jobs WHERE id=?", String.class, job))
        .isEqualTo(ACTOR);
  }

  @Test
  void rejectFirstDecisionUsesFailedAxisAndNullValidity() throws Exception {
    long job = pendingJob(OWNER);

    String response =
        mvc.perform(postJson("/jobs/" + job + "/reject", actorToken, body(FINGERPRINT)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.outcome").value("REJECTED"))
            .andExpect(jsonPath("$.data.firstDecision").value(true))
            .andExpect(jsonPath("$.data.status").value("FAILED"))
            .andExpect(jsonPath("$.data.approvalState").value("REJECTED"))
            .andExpect(jsonPath("$.data.decidedBy").value(ACTOR))
            .andExpect(jsonPath("$.data.approvalValidUntil").doesNotExist())
            .andExpect(jsonPath("$.data.reason").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(response).doesNotContain("specJson", "approvalSummaryJson");
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", job)).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", job)).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT lease_token FROM dataset_execution_jobs WHERE id=?", String.class, job))
        .isNull();
  }

  @Test
  void sameDirectionRetryPreservesFirstFactsWithoutNewAudit() throws Exception {
    long job = pendingJob(OWNER);

    MvcResult first =
        mvc.perform(postJson("/jobs/" + job + "/approve", actorToken, body(FINGERPRINT)))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode firstData = json.readTree(first.getResponse().getContentAsString()).path("data");

    MvcResult retry =
        mvc.perform(postJson("/jobs/" + job + "/approve", actorBToken, body(FINGERPRINT)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.outcome").value("ALREADY_DECIDED"))
            .andExpect(jsonPath("$.data.firstDecision").value(false))
            .andReturn();
    JsonNode retryData = json.readTree(retry.getResponse().getContentAsString()).path("data");

    assertThat(retryData.get("approvalFingerprint"))
        .isEqualTo(firstData.get("approvalFingerprint"));
    assertThat(retryData.get("rulesVersion")).isEqualTo(firstData.get("rulesVersion"));
    assertThat(retryData.get("format")).isEqualTo(firstData.get("format"));
    assertThat(retryData.get("allowedMaxRows")).isEqualTo(firstData.get("allowedMaxRows"));
    assertThat(retryData.get("allowedMaxBytes")).isEqualTo(firstData.get("allowedMaxBytes"));
    assertThat(retryData.get("decidedBy")).isEqualTo(firstData.get("decidedBy"));
    assertThat(retryData.get("decidedAt")).isEqualTo(firstData.get("decidedAt"));
    assertThat(retryData.get("approvalValidUntil"))
        .isEqualTo(firstData.get("approvalValidUntil"));
    assertThat(retryData.get("factsComplete")).isEqualTo(firstData.get("factsComplete"));
    assertThat(retryData.get("factsWarnings")).isEqualTo(firstData.get("factsWarnings"));
    assertThat(retryData.get("decidedBy").asText()).isEqualTo(ACTOR);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", job)).isEqualTo(1);
  }

  @Test
  void rejectRetryPreservesFailedAxisAndFirstActor() throws Exception {
    long job = pendingJob(OWNER);

    mvc.perform(postJson("/jobs/" + job + "/reject", actorToken, body(FINGERPRINT)))
        .andExpect(status().isOk());
    mvc.perform(postJson("/jobs/" + job + "/reject", actorBToken, body(FINGERPRINT)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.outcome").value("ALREADY_DECIDED"))
        .andExpect(jsonPath("$.data.firstDecision").value(false))
        .andExpect(jsonPath("$.data.status").value("FAILED"))
        .andExpect(jsonPath("$.data.approvalState").value("REJECTED"))
        .andExpect(jsonPath("$.data.decidedBy").value(ACTOR))
        .andExpect(jsonPath("$.data.approvalValidUntil").doesNotExist());

    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", job)).isEqualTo(1);
  }

  @Test
  void wrongFingerprintThenOppositeDecisionAre409WithoutRowFacts() throws Exception {
    long job = pendingJob(OWNER);
    mvc.perform(postJson("/jobs/" + job + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isOk());

    String mismatch =
        mvc.perform(postJson("/jobs/" + job + "/approve", actorBToken, body(OTHER_FINGERPRINT)))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.success").value(false))
            .andExpect(jsonPath("$.error.code").value("APPROVAL_FINGERPRINT_MISMATCH"))
            .andExpect(jsonPath("$.error.details").value("审批指纹与任务不一致"))
            .andExpect(jsonPath("$.error.retryable").value(false))
            .andExpect(jsonPath("$.error.fields.outcome").value("FINGERPRINT_MISMATCH"))
            .andExpect(jsonPath("$.data").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(mismatch)
        .doesNotContain(FINGERPRINT, OTHER_FINGERPRINT, OWNER, RULES_VERSION, "CSV", "5000");

    mvc.perform(postJson("/jobs/" + job + "/reject", actorBToken, body(FINGERPRINT)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("APPROVAL_OPPOSITE_DECISION"))
        .andExpect(jsonPath("$.error.fields.outcome").value("OPPOSITE_DECISION"))
        .andExpect(jsonPath("$.data").doesNotExist());

    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", job)).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", job)).isZero();
  }

  @Test
  void selfApprovalIs403BeforeFingerprintComparison() throws Exception {
    long job = pendingJob(OWNER);

    mvc.perform(postJson("/jobs/" + job + "/approve", ownerToken, body(OTHER_FINGERPRINT)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("APPROVAL_SELF_FORBIDDEN"))
        .andExpect(jsonPath("$.error.fields.outcome").value("SELF_APPROVAL_FORBIDDEN"))
        .andExpect(jsonPath("$.data").doesNotExist());
    assertNoDecisionAudit(job);
  }

  @Test
  void missingAndCrossTenantAreSame404() throws Exception {
    long foreignGame = activeGame(otherTenant);
    long foreign =
        insertJob(
            otherTenant,
            foreignGame,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "CSV");

    String missing =
        mvc.perform(
                postJson("/jobs/999999/approve", actorToken, body(FINGERPRINT))
                    .header(TRACE, "trace-decision-404"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error.code").value("APPROVAL_NOT_FOUND"))
            .andExpect(jsonPath("$.error.details").value("审批任务不存在"))
            .andExpect(jsonPath("$.error.fields.outcome").value("NOT_FOUND"))
            .andExpect(jsonPath("$.data").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();

    String crossTenant =
        mvc.perform(
                postJson("/jobs/" + foreign + "/approve", actorToken, body(FINGERPRINT))
                    .header(TRACE, "trace-decision-404"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error.code").value("APPROVAL_NOT_FOUND"))
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(crossTenant).isEqualTo(missing).doesNotContain(String.valueOf(foreign), OWNER);
  }

  @Test
  void notQueuedAndPendingExpiredAre409() throws Exception {
    long cancelled =
        insertJob(
            tenant,
            game,
            OWNER,
            "CANCELLED",
            "PENDING",
            null,
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "CSV");
    long expired =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().minusSeconds(60),
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "CSV");

    mvc.perform(postJson("/jobs/" + cancelled + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("APPROVAL_NOT_QUEUED"))
        .andExpect(jsonPath("$.error.fields.outcome").value("NOT_QUEUED"))
        .andExpect(jsonPath("$.data").doesNotExist());

    mvc.perform(postJson("/jobs/" + expired + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("APPROVAL_PENDING_EXPIRED"))
        .andExpect(jsonPath("$.error.fields.outcome").value("PENDING_EXPIRED"))
        .andExpect(jsonPath("$.data").doesNotExist());

    assertNoDecisionAudit(cancelled);
    assertNoDecisionAudit(expired);
  }

  @Test
  void illegalApprovalAxisIs500InvariantWithoutAudit() throws Exception {
    long job =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "NOT_REQUIRED",
            null,
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "CSV");

    mvc.perform(postJson("/jobs/" + job + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error.code").value("APPROVAL_INVARIANT"))
        .andExpect(jsonPath("$.error.details").value("审批裁决状态不满足服务端不变量"))
        .andExpect(jsonPath("$.error.retryable").value(false))
        .andExpect(jsonPath("$.error.fields.outcome").value("INVARIANT"))
        .andExpect(jsonPath("$.data").doesNotExist());
    assertNoDecisionAudit(job);
    assertThat(
            jdbc.queryForObject(
                "SELECT approval_state FROM dataset_execution_jobs WHERE id=?",
                String.class,
                job))
        .isEqualTo("NOT_REQUIRED");
  }

  @Test
  void nullFingerprintRowIsMismatchNotSuccess() throws Exception {
    long job =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            null,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "CSV");

    mvc.perform(postJson("/jobs/" + job + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("APPROVAL_FINGERPRINT_MISMATCH"))
        .andExpect(jsonPath("$.data").doesNotExist());
    assertNoDecisionAudit(job);
    assertThat(
            jdbc.queryForObject(
                "SELECT approval_state FROM dataset_execution_jobs WHERE id=?",
                String.class,
                job))
        .isEqualTo("PENDING");
  }

  @Test
  void incompleteFactsStillSucceedWithExactWarnings() throws Exception {
    long missingRules =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            null,
            5000L,
            4_000_000L,
            "CSV");
    long missingBudgets =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            RULES_VERSION,
            null,
            null,
            "CSV");
    long missingFormat =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            null);
    long oldRules =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            "rules-old-v0",
            5000L,
            4_000_000L,
            "CSV");

    mvc.perform(postJson("/jobs/" + missingRules + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.factsComplete").value(false))
        .andExpect(jsonPath("$.data.factsWarnings", hasSize(1)))
        .andExpect(jsonPath("$.data.factsWarnings[0]").value("RULES_VERSION_MISSING"));
    mvc.perform(postJson("/jobs/" + missingBudgets + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.factsComplete").value(false))
        .andExpect(jsonPath("$.data.factsWarnings", hasSize(1)))
        .andExpect(jsonPath("$.data.factsWarnings[0]").value("BUDGET_MISSING"));
    mvc.perform(postJson("/jobs/" + missingFormat + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.factsComplete").value(false))
        .andExpect(jsonPath("$.data.factsWarnings", hasSize(1)))
        .andExpect(jsonPath("$.data.factsWarnings[0]").value("FORMAT_MISSING"));
    mvc.perform(postJson("/jobs/" + oldRules + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.factsComplete").value(true))
        .andExpect(jsonPath("$.data.factsWarnings", hasSize(0)));

    assertThat(decisionAuditTotal()).isEqualTo(4);
  }

  @Test
  void unknownNonBlankFormatIsPreservedAndCompleteOnFirstAndRetry() throws Exception {
    String legacyFormat = "LEGACY_FORMAT";
    long unknownFormat =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            legacyFormat);
    long nullFormat =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            null);

    mvc.perform(postJson("/jobs/" + unknownFormat + "/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.outcome").value("APPROVED"))
        .andExpect(jsonPath("$.data.firstDecision").value(true))
        .andExpect(jsonPath("$.data.format").value(legacyFormat))
        .andExpect(jsonPath("$.data.factsComplete").value(true))
        .andExpect(jsonPath("$.data.factsWarnings", hasSize(0)))
        .andExpect(jsonPath("$.data.approvalValidUntil").isNotEmpty());

    mvc.perform(postJson("/jobs/" + unknownFormat + "/approve", actorBToken, body(FINGERPRINT)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.outcome").value("ALREADY_DECIDED"))
        .andExpect(jsonPath("$.data.firstDecision").value(false))
        .andExpect(jsonPath("$.data.format").value(legacyFormat))
        .andExpect(jsonPath("$.data.factsComplete").value(true))
        .andExpect(jsonPath("$.data.factsWarnings", hasSize(0)))
        .andExpect(jsonPath("$.data.decidedBy").value(ACTOR));

    mvc.perform(postJson("/jobs/" + nullFormat + "/approve", actorBToken, body(FINGERPRINT)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.format").doesNotExist())
        .andExpect(jsonPath("$.data.factsComplete").value(false))
        .andExpect(jsonPath("$.data.factsWarnings", hasSize(1)))
        .andExpect(jsonPath("$.data.factsWarnings[0]").value("FORMAT_MISSING"));

    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", unknownFormat)).isEqualTo(1);
    assertThat(decisionAuditTotal()).isEqualTo(2);
  }

  static Stream<Arguments> requiredBodies() {
    return Stream.of(
        Arguments.of("no body", null),
        Arguments.of("empty object", "{}"),
        Arguments.of("explicit null field", "{\"approvalFingerprint\":null}"),
        Arguments.of("json null body", "null"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("requiredBodies")
  void requiredFingerprintIs422(String name, String requestBody) throws Exception {
    long job = pendingJob(OWNER);
    mvc.perform(postJson("/jobs/" + job + "/approve", actorToken, requestBody))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error.code").value("APPROVAL_FINGERPRINT_REQUIRED"))
        .andExpect(jsonPath("$.error.details").value("必须提供审批指纹"))
        .andExpect(jsonPath("$.error.retryable").value(false))
        .andExpect(jsonPath("$.error.fields.approvalFingerprint").value("必须提供审批指纹"))
        .andExpect(jsonPath("$.data").doesNotExist());
    assertNoDecisionAudit(job);
    assertThat(
            jdbc.queryForObject(
                "SELECT approval_state FROM dataset_execution_jobs WHERE id=?",
                String.class,
                job))
        .isEqualTo("PENDING");
  }

  static Stream<Arguments> invalidFingerprints() {
    String hex63 = FINGERPRINT.substring(0, 63);
    String hex65 = FINGERPRINT + "0";
    String nonHex = "g" + FINGERPRINT.substring(1);
    String prefixed = "0x" + FINGERPRINT.substring(2);
    String leadingSpace = " " + FINGERPRINT;
    String internalSpace =
        FINGERPRINT.substring(0, 32) + " " + FINGERPRINT.substring(32);
    return Stream.of(
        Arguments.of("empty", ""),
        Arguments.of("blank", "   "),
        Arguments.of("short", "abc"),
        Arguments.of("63", hex63),
        Arguments.of("65", hex65),
        Arguments.of("non-hex", nonHex),
        Arguments.of("0x prefix", prefixed),
        Arguments.of("leading space", leadingSpace),
        Arguments.of("internal space", internalSpace));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidFingerprints")
  void invalidFingerprintIs422(String name, String fingerprint) throws Exception {
    long job = pendingJob(OWNER);
    mvc.perform(postJson("/jobs/" + job + "/approve", actorToken, body(fingerprint)))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.error.code").value("APPROVAL_FINGERPRINT_INVALID"))
        .andExpect(jsonPath("$.error.details").value("审批指纹必须为完整64位hex"))
        .andExpect(jsonPath("$.error.retryable").value(false))
        .andExpect(jsonPath("$.error.fields.approvalFingerprint").value("必须为完整64位hex"))
        .andExpect(jsonPath("$.data").doesNotExist());
    assertNoDecisionAudit(job);
  }

  static Stream<Arguments> malformedBodies() {
    return Stream.of(
        Arguments.of("bad json", "{"),
        Arguments.of("whitespace body", "   "),
        Arguments.of("numeric", "{\"approvalFingerprint\":123}"),
        Arguments.of("boolean", "{\"approvalFingerprint\":true}"),
        Arguments.of("array", "{\"approvalFingerprint\":[]}"),
        Arguments.of("object", "{\"approvalFingerprint\":{}}"),
        Arguments.of(
            "unknown reason", "{\"approvalFingerprint\":\"" + FINGERPRINT + "\",\"reason\":\"x\"}"),
        Arguments.of(
            "unknown verdict",
            "{\"approvalFingerprint\":\"" + FINGERPRINT + "\",\"verdict\":\"APPROVE\"}"),
        Arguments.of(
            "second fingerprint",
            "{\"approvalFingerprint\":\""
                + FINGERPRINT
                + "\",\"decidedFingerprint\":\""
                + OTHER_FINGERPRINT
                + "\"}"),
        Arguments.of(
            "trailing content", "{\"approvalFingerprint\":\"" + FINGERPRINT + "\"}{}"),
        Arguments.of(
            "duplicate field",
            "{\"approvalFingerprint\":\""
                + FINGERPRINT
                + "\",\"approvalFingerprint\":\""
                + OTHER_FINGERPRINT
                + "\"}"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformedBodies")
  void malformedSyntaxTypeOrUnknownFieldIs400(String name, String requestBody) throws Exception {
    long job = pendingJob(OWNER);
    mvc.perform(postJson("/jobs/" + job + "/approve", actorToken, requestBody))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        .andExpect(jsonPath("$.error.retryable").value(false))
        .andExpect(jsonPath("$.data").doesNotExist());
    assertNoDecisionAudit(job);
  }

  @Test
  void malformedBodyIs400EvenWithoutMethodPermission() throws Exception {
    long job = pendingJob(OWNER);
    mvc.perform(postJson("/jobs/" + job + "/approve", viewerToken, "{"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    assertNoDecisionAudit(job);
  }

  @Test
  void nonNumericPathIdIs400() throws Exception {
    mvc.perform(postJson("/jobs/abc/approve", actorToken, body(FINGERPRINT)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        .andExpect(jsonPath("$.data").doesNotExist());
  }

  @Test
  void negativeAndZeroIdsAreLookedUpAndBecome404() throws Exception {
    for (String id : new String[] {"-1", "0"}) {
      mvc.perform(postJson("/jobs/" + id + "/approve", actorToken, body(FINGERPRINT)))
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.error.code").value("APPROVAL_NOT_FOUND"))
          .andExpect(jsonPath("$.data").doesNotExist());
    }
  }
}
