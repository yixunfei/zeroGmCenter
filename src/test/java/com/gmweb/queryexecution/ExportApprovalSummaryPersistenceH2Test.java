package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.*;
import com.gmweb.questions.*;
import com.gmweb.queryexecution.approval.ApprovalReason;
import com.gmweb.queryexecution.approval.ApprovalSummary;
import com.gmweb.queryexecution.approval.ApprovalSummaryCodec;
import com.gmweb.queryexecution.approval.FieldExportProfile;
import com.gmweb.queryexecution.approval.ScopeCategory;
import com.gmweb.repo.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 审批摘要投影持久化的 H2 定向验证（H20-EXPORT-APPROVAL-HTTP-SUMMARY / R1）。
 *
 * <p>回答本卡的准入/反例四问：
 * <ol>
 *   <li><b>新行写入</b>：受理建行时 {@code approval_summary_json} 为严格 schema v1，可被
 *       {@link ApprovalSummaryCodec} 解析，且估计类别/原因/字段投影/范围/格式可执行性与
 *       该次受理事实一致；展示上界与该行冻结预算一致（受理时上限 500 行 / 4096 字节）；</li>
 *   <li><b>幂等复用不重写</b>：同键同指纹重复受理保留原摘要字节（含人为改写的既有值），
 *       不建第二行、不新增审计；同键异指纹仍按既有 409 冲突语义，原行摘要与指纹不变；</li>
 *   <li><b>原子回滚</b>：摘要编码失败时受理整体回滚——零任务行、零 QUEUED/REQUIRED 审计，
 *       不产生半行、也不被误归为幂等成功；</li>
 *   <li><b>旧行 NULL 与列形态</b>：V52 前的历史行不因新受理获得摘要；V52 列宽与可空性由
 *       {@code ApprovalMigrationScenarios#summaryColumnIsNullableWithoutIndexOrBackfill}
 *       以真实 JDBC 元数据断言（H2 + 可选 MySQL），本类不重复该元数据检查。</li>
 * </ol>
 *
 * <p>边界：本类不验证审批 HTTP 契约、详情/pending 查询、值映射或指纹重算；NOT_REQUIRED
 * 经三入口在本切片不可达（字节恒 UNKNOWN → SIZE_UNKNOWN 语义 → REQUIRED），其摘要形态由
 * {@code ApprovalSummaryCodecTest} 的投影单测覆盖，此处不伪造集成路径。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:export-approval-summary;MODE=MySQL;DB_CLOSE_DELAY=-1",
      "app.auth.rate-limit=1000",
      "app.data-platform.worker.enabled=false",
      "app.data-platform.export.max-rows=500",
      "app.data-platform.export.daily-rows=600",
      "app.data-platform.export.max-bytes=4096"
    })
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ExportApprovalSummaryPersistenceH2Test {
  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.data-platform.export.directory", () -> "target/export-approval-summary");
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired DatasetJobRepository jobs;
  @MockBean DatasetQueryPlanner planner;
  @MockBean DatasetStreamFactory factory;

  String admin;
  long game, dataset, question;
  final PreviewRequest definition =
      new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);

  @BeforeEach
  void setup() throws Exception {
    jobs.deleteAll();
    jdbc.update("delete from audit_logs");
    admin = login();
    Game project = new Game();
    project.setTenantId(1L);
    project.setGameKey(UUID.randomUUID().toString());
    project.setName("SummaryPersistence");
    game = games.save(project).getId();
    dataset =
        call(
                post("/api/data-platform/datasets"),
                new DatasetForm(
                    game, "players", "Players", List.of(new Field("name", ValueType.STRING, false)), 0),
                admin,
                200)
            .path("id")
            .asLong();
    when(planner.prepare(eq(dataset), any()))
        .thenReturn(
            new DatasetQueryPlanner.Prepared(
                new DatasetView(
                    dataset,
                    game,
                    "players",
                    "Players",
                    List.of(new Field("name", ValueType.STRING, false)),
                    0),
                null,
                null,
                new PreviewPlan(
                    dataset,
                    "Players",
                    "MYSQL",
                    "Default",
                    definition.context(),
                    20,
                    1000000,
                    10,
                    0,
                    "PREVIEW_ONLY",
                    new ExecutionStamp(dataset, 1, 1, 1, Map.of("dataset", 0L)),
                    List.of())));
    question =
        call(
                post("/api/data-platform/questions"),
                new QuestionContract.Form(
                    "Players", "", dataset, definition, QuestionContract.Visibility.PRIVATE, null, 0),
                admin,
                200)
            .path("id")
            .asLong();
  }

  @Test
  void requiredRowPersistsStrictV1SummaryMatchingAdmissionFacts() throws Exception {
    long id = submit(map(key()));

    Map<String, Object> row = job(id);
    String summaryJson = (String) row.get("approval_summary_json");
    assertThat(summaryJson).as("受理建行必须写入摘要投影").isNotNull();

    ApprovalSummary summary = ApprovalSummaryCodec.decode(summaryJson);
    // 完整导出为全量读取（字节恒 UNKNOWN）+ 阈值未配置 → 两轴 UNKNOWN；不伪造 0。
    assertThat(summary.estimateRows().kind()).isEqualTo(ApprovalSummary.Kind.UNKNOWN);
    assertThat(summary.estimateRows().value()).isNull();
    assertThat(summary.estimateBytes().kind()).isEqualTo(ApprovalSummary.Kind.UNKNOWN);
    assertThat(summary.estimateBytes().value()).isNull();
    // 原因沿用判定器原顺序与枚举名：阈值未配置在前，范围未免审在后。
    assertThat(summary.reasons())
        .containsExactly(ApprovalReason.THRESHOLD_UNCONFIGURED, ApprovalReason.SCOPE_REQUIRES_APPROVAL);
    assertThat(summary.fieldProfile()).isEqualTo(FieldExportProfile.CLEAN);
    assertThat(summary.scopeCategory()).isEqualTo(ScopeCategory.SELF_SINGLE_GAME);
    assertThat(summary.formatExecutable()).isTrue();

    // 展示上界取 min(冻结预算, 受理时执行上限)；冻结预算本身即该 min 的结果，
    // 故与行内既有预算列一致，证明摘要与既有列来自同一次归一化事实。
    assertThat(summary.estimateRows().displayUpper())
        .isEqualTo(((Number) row.get("allowed_max_rows")).longValue());
    assertThat(summary.estimateBytes().displayUpper())
        .isEqualTo(((Number) row.get("allowed_max_bytes")).longValue());

    // 投影无敏感槽位：序列化结果只含 schema 允许的枚举/数值事实。
    assertThat(summaryJson)
        .doesNotContainIgnoringCase("filter")
        .doesNotContainIgnoringCase("fingerprint")
        .doesNotContainIgnoringCase("query")
        .doesNotContainIgnoringCase("password");

    // 既有审批列与审计语义不变。
    assertThat(row.get("approval_state")).isEqualTo("PENDING");
    assertThat((String) row.get("approval_fingerprint")).hasSize(64).matches("^[0-9a-f]{64}$");
    assertThat(row.get("approval_rules_version")).isEqualTo("policy-test-v1");
    assertThat(auditCount(ExportAdmissionService.ACTION_QUEUED)).isEqualTo(1);
    assertThat(auditCount(ExportAdmissionService.ACTION_APPROVAL_REQUIRED)).isEqualTo(1);
  }

  @Test
  void repeatedAdmissionWithSameFingerprintKeepsOriginalSummaryBytes() throws Exception {
    String requestKey = key();
    long id = submit(map(requestKey));
    // 人为改写既有摘要：复用路径必须保留该行原值，证明不会"顺手重写"摘要。
    String marker =
        "{\"schema\":\"approval-summary-v1\",\"estimate\":{"
            + "\"rows\":{\"kind\":\"UNKNOWN\",\"value\":null,\"displayUpper\":11},"
            + "\"bytes\":{\"kind\":\"UNKNOWN\",\"value\":null,\"displayUpper\":1024}},"
            + "\"reasons\":[\"THRESHOLD_UNCONFIGURED\",\"SCOPE_REQUIRES_APPROVAL\"],"
            + "\"fieldProfile\":\"CLEAN\",\"scopeCategory\":\"SELF_SINGLE_GAME\","
            + "\"formatExecutable\":true}";
    jdbc.update("update dataset_execution_jobs set approval_summary_json=? where id=?", marker, id);
    Map<String, Object> before = job(id);
    int auditsBefore = auditCount(ExportAdmissionService.ACTION_QUEUED);

    submit(map(requestKey));

    assertThat(jobCount()).isEqualTo(1);
    Map<String, Object> after = job(id);
    assertThat(after.get("approval_summary_json")).isEqualTo(marker);
    assertThat(after.get("approval_fingerprint")).isEqualTo(before.get("approval_fingerprint"));
    assertThat(auditCount(ExportAdmissionService.ACTION_QUEUED)).isEqualTo(auditsBefore);
  }

  @Test
  void sameRequestKeyWithDifferentFingerprintConflictsAndLeavesOriginalSummary() throws Exception {
    String requestKey = key();
    long id = submit(Map.of("version", 0, "requestKey", requestKey, "requestedMaxRows", 100));
    Map<String, Object> before = job(id);

    // 同键异事实：既有 409 冲突语义不变，原行摘要/预算/指纹均不被覆盖。
    call(
        post("/api/data-platform/questions/" + question + "/exports"),
        Map.of("version", 0, "requestKey", requestKey, "requestedMaxRows", 200),
        admin,
        409);

    assertThat(jobCount()).isEqualTo(1);
    Map<String, Object> after = job(id);
    assertThat(after.get("approval_summary_json")).isEqualTo(before.get("approval_summary_json"));
    assertThat(after.get("approval_fingerprint")).isEqualTo(before.get("approval_fingerprint"));
    assertThat(((Number) after.get("allowed_max_rows")).longValue()).isEqualTo(100L);
    // 摘要展示上界随该行冻结预算（100 行），不被后续异事实请求改写。
    assertThat(ApprovalSummaryCodec.decode((String) after.get("approval_summary_json"))
            .estimateRows()
            .displayUpper())
        .isEqualTo(100L);
  }

  @Test
  void codecFailureRollsBackRowAndAuditAtomically() throws Exception {
    // 唯一可控的编码失败注入：编码抛错即写入阶段异常（服务端受控 409 INVALID_STATE，
    // 与审计写入失败同一语义），调用方最外层事务必须整体回滚。
    try (MockedStatic<ApprovalSummaryCodec> codec = mockStatic(ApprovalSummaryCodec.class)) {
      codec
          .when(() -> ApprovalSummaryCodec.encode(any()))
          .thenThrow(new IllegalStateException("注入的摘要编码失败"));

      call(
          post("/api/data-platform/questions/" + question + "/exports"),
          map(key()),
          admin,
          409);
    }

    assertThat(jobCount()).as("编码失败不得留下半行").isZero();
    assertThat(auditCount(ExportAdmissionService.ACTION_QUEUED)).isZero();
    assertThat(auditCount(ExportAdmissionService.ACTION_APPROVAL_REQUIRED)).isZero();
  }

  @Test
  void historicalRowWithoutSummaryStaysNullAndIsNotBackfilled() throws Exception {
    // V52 前形态的历史行：以列 NULL 直接插入，不经过受理服务。
    jdbc.update(
        "INSERT INTO dataset_execution_jobs"
            + " (tenant_id, game_id, owner, question_id, question_version, name, request_key,"
            + " spec_json, policy_stamp, status, approval_state, approval_fingerprint,"
            + " approval_rules_version, allowed_max_rows, allowed_max_bytes, format, created_at)"
            + " VALUES (1, ?, 'legacy-owner', ?, 1, 'legacy', ?, '{}', 'stamp', 'SUCCEEDED',"
            + " 'NOT_REQUIRED', ?, 'policy-test-v1', 500, 4096, 'CSV', CURRENT_TIMESTAMP)",
        game,
        question,
        key(),
        "0123456789abcdef".repeat(4));
    long legacyId =
        jdbc.queryForObject("select id from dataset_execution_jobs where name='legacy'", Long.class);

    submit(map(key()));

    assertThat(job(legacyId).get("approval_summary_json"))
        .as("历史行保持 NULL：新受理不回填")
        .isNull();
    assertThat(job(legacyId).get("approval_state")).isEqualTo("NOT_REQUIRED");
    assertThat(jobCount()).isEqualTo(2);
  }

  // ---- 夹具与工具 ----

  private static Map<String, Object> map(String requestKey) {
    return Map.of("version", 0, "requestKey", requestKey);
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }

  private long submit(Map<String, Object> body) throws Exception {
    return call(post("/api/data-platform/questions/" + question + "/exports"), body, admin, 200)
        .path("id")
        .asLong();
  }

  private long jobCount() {
    return jdbc.queryForObject("select count(*) from dataset_execution_jobs", Long.class);
  }

  private Map<String, Object> job(long id) {
    return jdbc.queryForMap("select * from dataset_execution_jobs where id=?", id);
  }

  private int auditCount(String action) {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where action=?", Integer.class, action);
  }

  private String login() throws Exception {
    String username = "summary-" + UUID.randomUUID();
    User user = new User();
    user.setUsername(username);
    user.setPassword(encoder.encode("admission-test-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    users.save(user);
    return call(
            post("/api/auth/login"),
            Map.of("username", username, "password", "admission-test-password"),
            null,
            200)
        .path("token")
        .asText();
  }

  private JsonNode call(
      MockHttpServletRequestBuilder request, Object body, String token, int expected)
      throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null)
      request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andReturn().getResponse();
    assertThat(response.getStatus())
        .as(
            "HTTP status; safe response: %s",
            response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
