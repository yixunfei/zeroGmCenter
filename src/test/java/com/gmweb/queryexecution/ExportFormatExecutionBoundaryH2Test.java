package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.model.Game;
import com.gmweb.model.Tenant;
import com.gmweb.model.User;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.ExportApprovalAdmissionRules;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.TenantContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * H20-EXPORT-APPROVAL-HTTP-READ-FACTS / R2（问题 H20-HTTP-READ-FACTS-UNSUPPORTED-FORMAT-EXECUTION-01）：
 * 数据库 {@code format} 是无值域 CHECK 的 VARCHAR(20)，已接受 DECISION-API 可批准非空未知格式行；
 * 批准后候选与领取门不筛格式，修复前 {@code DatasetJobRunner} 会把该行交给固定 CSV Writer 静默
 * 发布 .csv 并标记 SUCCEEDED（格式语义错配且无失败提示）。
 *
 * <p>本组用真实 H2 行 + 真实 claim 锁内门 + 真实 approve 决策服务 + 真实 ExportArtifacts 文件系统
 * 证明：任何非空且当前不可执行的格式（未知 LEGACY_FORMAT）在读取源数据/创建 Writer 之前失败关闭，
 * 任务终态 FAILED、无产物、无成功审计、失败消息不含格式原值；NULL format 保持 R3 §1.1.6 既有
 * claim 语义，CSV 正例仍成功导出。JSON-WRITER R1 落地后 JSON 已可执行：本组新增端到端正例，
 * 断言真实 `.json` 产物字节与最终 byteCount，而不是继续把 JSON 当作失败关闭样本。
 *
 * <p>R3（问题 H20-HTTP-READ-FACTS-UNSUPPORTED-FORMAT-AUDIT-TENANT-01）：标准 worker 线程没有
 * 请求 TenantContext（普通 ThreadLocal 不继承），失败审计若不在任务身份上下文中执行，会被
 * AuditService 空上下文默认写到租户 1 且丢失 game scope。tenant=2 反例在调用 Runner 前只清空
 * 上下文（模拟 worker 前提，不手工设置租户 2），断言失败审计恰一条且 tenant_id 等于行租户、
 * 租户 1 下无该任务失败审计、audit game_id 等于任务行、返回后进入前上下文恢复为空。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:format-exec-boundary;MODE\\=MySQL;DB_CLOSE_DELAY\\=-1;LOCK_TIMEOUT\\=10000",
      "app.data-platform.worker.enabled=false",
      "app.scheduler.enabled=false",
      "app.platform.query.approval-approved-ttl-seconds=3600",
      "app.data-platform.export.max-rows=500",
      "app.data-platform.export.daily-rows=600",
      "app.data-platform.export.max-bytes=4096"
    })
class ExportFormatExecutionBoundaryH2Test {

  static final Path DIRECTORY =
      Path.of("target", "format-exec-boundary-" + UUID.randomUUID()).toAbsolutePath();

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.data-platform.export.directory", DIRECTORY::toString);
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired DatasetJobRepository jobs;
  @Autowired DatasetJobRunner runner;
  @Autowired ExportApprovalDecisionService decisions;
  @Autowired ExportApprovalAdmissionRules rules;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired TenantRepository tenants;
  @Autowired RoutingJson routing;
  @MockBean DatasetStreamFactory factory;
  @MockBean ExportPolicy policy;

  private static final String APPROVER = "format-boundary-approver";
  private static final String TENANT_TWO_APPROVER = "format-boundary-approver-t2";
  private long game;

  @BeforeEach
  void reset() throws Exception {
    jobs.deleteAll();
    jdbc.update("DELETE FROM audit_logs");
    users.deleteAll();
    User approver = new User();
    approver.setUsername(APPROVER);
    approver.setPassword("format-boundary-test-password");
    approver.setRole("ADMIN");
    approver.setTenantId(1L);
    approver.setEnabled(true);
    users.save(approver);
    Game row = new Game();
    row.setTenantId(1L);
    row.setGameKey(UUID.randomUUID().toString());
    row.setName("format-exec-boundary");
    row.setEnabled(true);
    game = games.save(row).getId();
    // CSV/NULL 正例依赖一次完整成功的流读取；工厂在 @BeforeEach 装配（JUnit 先于本类
    // @BeforeEach 重置 mock，方法内装配对同一 mock 的正例不可见）。
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(true);
    when(stream.next(anyInt(), anyLong()))
        .thenReturn(
            new DatasetStream.Batch(
                List.of(new Field("name", ValueType.STRING, true)),
                List.of(Map.of("name", "Ada")),
                false,
                "format-exec-boundary"));
    when(factory.open(anyLong(), any(), any(), any())).thenReturn(stream);
  }

  @ParameterizedTest(name = "non-executable format [{0}] fails before touching the source stream")
  @ValueSource(strings = {"LEGACY_FORMAT"})
  void unsupportedNonNullFormatFailsClosedWithoutCsvArtifact(String format) throws Exception {
    long id = approvedJob(format);

    runner.run(id);

    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("FAILED");
    assertThat(job.getArtifactKey()).isNull();
    assertThat(job.getFailure()).isEqualTo("导出格式当前不支持执行，请使用 CSV");
    assertThat(job.getFailure()).doesNotContain(format);
    verify(factory, never()).open(anyLong(), any(), any(), any());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action='DATASET_EXPORT_FAILED' AND target=?",
                Integer.class,
                Long.toString(id)))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action='DATASET_EXPORT_SUCCEEDED' AND target=?",
                Integer.class,
                Long.toString(id)))
        .isZero();
    // 本 id 无任何已发布产物或 .part 残留（共享目录按 id 前缀过滤，不受其他用例干扰）。
    assertThat(artifactsOf(id)).isEmpty();
  }

  @Test
  void csvRowStillExportsThroughClaimApprovalAndRunner() {
    long id = approvedJob("CSV");

    runner.run(id);

    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(job.getArtifactKey()).endsWith(".csv");
    assertThat(artifactsOf(id)).containsExactly(job.getArtifactKey());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action='DATASET_EXPORT_SUCCEEDED' AND target=?",
                Integer.class,
                Long.toString(id)))
        .isEqualTo(1);
  }

  @Test
  void jsonFormatNowExportsJsonArtifactWithExactBytes() throws Exception {
    long id = approvedJob("JSON");

    runner.run(id);

    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(job.getArtifactKey()).endsWith(".json");
    assertThat(artifactsOf(id)).containsExactly(job.getArtifactKey());
    String content = Files.readString(DIRECTORY.resolve(job.getArtifactKey()));
    assertThat(content).isEqualTo("[\n{\"name\":\"Ada\"}\n]\n");
    assertThat(job.getByteCount()).isEqualTo(content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action='DATASET_EXPORT_SUCCEEDED' AND target=?",
                Integer.class,
                Long.toString(id)))
        .isEqualTo(1);
  }

  @Test
  void nullFormatKeepsExistingClaimSemantics() {
    long id = approvedJob(null);

    runner.run(id);

    // R3 §1.1.6：SQL NULL format 不影响当前 CSV claim，Runner 按既有语义成功导出。
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(job.getArtifactKey()).endsWith(".csv");
  }

  @Test
  void tenantTwoFailureAuditAttributedToRowTenantNotFallbackTenantOne() {
    TenantTwoJob fixture = approvedTenantTwoJob("LEGACY_FORMAT");
    long id = fixture.jobId();
    long rowTenant = fixture.tenantId();
    // 行租户必须非 1，才能区分真实归属与 AuditService 空上下文 fallback（默认租户 1）。
    assertThat(rowTenant).isNotEqualTo(1L);

    // 模拟标准 worker 线程前提：进入 Runner 前无任何请求 TenantContext/SecurityContext
    // （DatasetExecutionWorker 普通线程不继承；此处只清空，不手工设置行租户，
    // 归属必须只来自锁内 claim 返回并由本调用领取的任务行事实）。
    TenantContext.clear();
    SecurityContextHolder.clearContext();
    assertThat(TenantContext.get()).isNull();
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

    runner.run(id);

    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("FAILED");
    assertThat(job.getArtifactKey()).isNull();
    assertThat(job.getFailure()).isEqualTo("导出格式当前不支持执行，请使用 CSV");
    assertThat(job.getFailure()).doesNotContain("LEGACY_FORMAT");
    verify(factory, never()).open(anyLong(), any(), any(), any());
    // DATASET_EXPORT_FAILED 恰一条：tenant_id 等于行租户、game_id 等于任务行；
    // 租户 1 下不存在该任务的失败审计（V02：无上下文 fallback 会错写租户 1）。
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action='DATASET_EXPORT_FAILED'"
                    + " AND target=? AND tenant_id=?",
                Integer.class,
                Long.toString(id),
                rowTenant))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action='DATASET_EXPORT_FAILED'"
                    + " AND target=? AND tenant_id=1",
                Integer.class,
                Long.toString(id)))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT game_id FROM audit_logs WHERE action='DATASET_EXPORT_FAILED' AND target=?",
                Long.class,
                Long.toString(id)))
        .isEqualTo(job.getGameId());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action='DATASET_EXPORT_SUCCEEDED' AND target=?",
                Integer.class,
                Long.toString(id)))
        .isZero();
    // 本 id 无任何已发布产物或 .part 残留，源 stream 零交互。
    assertThat(artifactsOf(id)).isEmpty();
    // 失败分支返回前必须恢复进入前的 ThreadLocal/SecurityContext（本用例进入前为空）。
    assertThat(TenantContext.get()).isNull();
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
  }

  /** 真实 approve（H2 持久化行 + 真实决策服务），随后 worker 候选谓词必须能召回该行。 */
  private long approvedJob(String format) {
    DatasetJob job = new DatasetJob();
    job.setTenantId(1L);
    job.setGameId(game);
    job.setOwner("format-boundary-owner");
    job.setQuestionId(7L);
    job.setQuestionVersion(3L);
    job.setName("格式执行边界定向");
    job.setRequestKey(UUID.randomUUID().toString());
    job.setSpecJson(specJson());
    job.setPolicyStamp("policy-stamp");
    job.setStatus("QUEUED");
    job.setApprovalState(ApprovalState.PENDING);
    job.setApprovalFingerprint("0123456789abcdef".repeat(4));
    job.setApprovalRulesVersion(rules.config().rulesVersion());
    job.setAllowedMaxRows(500L);
    job.setAllowedMaxBytes(4096L);
    job.setFormat(format);
    job.setPendingExpiresAt(Instant.now().plusSeconds(3600));
    job = jobs.saveAndFlush(job);
    long id = job.getId();

    approve(id, job.getApprovalFingerprint());

    DatasetJob approved = jobs.findById(id).orElseThrow();
    assertThat(approved.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(approved.getFormat()).isEqualTo(format);
    assertThat(
            jdbc.queryForList(
                "SELECT id FROM dataset_execution_jobs WHERE id=? AND status='QUEUED'"
                    + " AND approval_state='APPROVED' AND approval_valid_until>CURRENT_TIMESTAMP(6)",
                Long.class,
                id))
        .containsExactly(id);
    return id;
  }

  private void approve(long id, String fingerprint) {
    var authentication = new UsernamePasswordAuthenticationToken(APPROVER, null, List.of());
    authentication.setDetails(1L);
    SecurityContextHolder.getContext().setAuthentication(authentication);
    TenantContext.set(1L);
    try {
      decisions.decide(
          new ExportApprovalDecisionCommand(
              id, ExportApprovalDecisionCommand.Verdict.APPROVE, fingerprint));
    } finally {
      SecurityContextHolder.clearContext();
      TenantContext.clear();
    }
  }

  /** tenant=2 反例夹具：真实 H2 行 + 真实非 1 租户 approve；approver/game 数据均放在该租户。 */
  private TenantTwoJob approvedTenantTwoJob(String format) {
    Tenant tenant = new Tenant();
    tenant.setTenantKey(UUID.randomUUID().toString());
    tenant.setName("format-exec-boundary-tenant-two");
    long rowTenant = tenants.save(tenant).getId();

    User approver = new User();
    approver.setUsername(TENANT_TWO_APPROVER);
    approver.setPassword("format-boundary-test-password");
    approver.setRole("ADMIN");
    approver.setTenantId(rowTenant);
    approver.setEnabled(true);
    users.save(approver);
    Game row = new Game();
    row.setTenantId(rowTenant);
    row.setGameKey(UUID.randomUUID().toString());
    row.setName("format-exec-boundary-tenant-two");
    row.setEnabled(true);
    long tenantTwoGame = games.save(row).getId();

    DatasetJob job = new DatasetJob();
    job.setTenantId(rowTenant);
    job.setGameId(tenantTwoGame);
    job.setOwner("format-boundary-owner-t2");
    job.setQuestionId(7L);
    job.setQuestionVersion(3L);
    job.setName("格式执行边界定向租户2");
    job.setRequestKey(UUID.randomUUID().toString());
    job.setSpecJson(specJson());
    job.setPolicyStamp("policy-stamp");
    job.setStatus("QUEUED");
    job.setApprovalState(ApprovalState.PENDING);
    job.setApprovalFingerprint("0123456789abcdef".repeat(4));
    job.setApprovalRulesVersion(rules.config().rulesVersion());
    job.setAllowedMaxRows(500L);
    job.setAllowedMaxBytes(4096L);
    job.setFormat(format);
    job.setPendingExpiresAt(Instant.now().plusSeconds(3600));
    job = jobs.saveAndFlush(job);
    long id = job.getId();

    // 真实 approve：行租户身份 + 真实决策服务（CAS 按行租户过滤）。
    var authentication =
        new UsernamePasswordAuthenticationToken(TENANT_TWO_APPROVER, null, List.of());
    authentication.setDetails(rowTenant);
    SecurityContextHolder.getContext().setAuthentication(authentication);
    TenantContext.set(rowTenant);
    try {
      decisions.decide(
          new ExportApprovalDecisionCommand(
              id, ExportApprovalDecisionCommand.Verdict.APPROVE, job.getApprovalFingerprint()));
    } finally {
      SecurityContextHolder.clearContext();
      TenantContext.clear();
    }

    DatasetJob approved = jobs.findById(id).orElseThrow();
    assertThat(approved.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(approved.getFormat()).isEqualTo(format);
    assertThat(
            jdbc.queryForList(
                "SELECT id FROM dataset_execution_jobs WHERE id=? AND tenant_id=?"
                    + " AND status='QUEUED' AND approval_state='APPROVED'"
                    + " AND approval_valid_until>CURRENT_TIMESTAMP(6)",
                Long.class,
                id,
                rowTenant))
        .containsExactly(id);
    return new TenantTwoJob(id, rowTenant);
  }

  /** tenant=2 反例夹具结果：任务 id + 非 1 行租户 id（tenants 自增生成）。 */
  private record TenantTwoJob(long jobId, long tenantId) {}

  private String specJson() {
    PreviewRequest definition =
        new PreviewRequest(
            new Context(1L, null, null, 3L), List.of("name"), List.of(), List.of(), 100);
    return routing.write(
        new Spec(9L, definition, new ExecutionStamp(9L, 11L, 13L, 17L, Map.of("dataset", 2L))));
  }

  /** 本任务 id 前缀的产物清单（artifact key 形如 {@code <id>-<token>.csv}）。 */
  private List<String> artifactsOf(long id) {
    try {
      if (!Files.isDirectory(DIRECTORY)) return List.of();
      try (var files = Files.list(DIRECTORY)) {
        return files
            .map(path -> path.getFileName().toString())
            .filter(name -> name.startsWith(id + "-"))
            .sorted()
            .toList();
      }
    } catch (Exception failure) {
      throw new AssertionError(failure);
    }
  }
}
