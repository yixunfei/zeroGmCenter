package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.routing.RoutingJson;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.service.AuditService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 疑问（H20-EXPORT-APPROVAL-EXECUTION-BUDGET / R1，R5 §4.3/§4.6）：任务行冻结 allowed_max_rows=1000、
 * allowed_max_bytes=4096 之后，运行期全局 ExecutionLimits 变成 500/2048（收紧）或 5000/8192（放宽），
 * Runner 的流批上限与 Writer 写前字节校验是否仍读取全局配置？
 *
 * <p>最小用例：同一冻结行分别在收紧与放宽的全局配置下执行一次；批内容为一个约 3000 字节的单元格。
 * 证据类型：受控单元（mock 流/Store + 真实 ExportArtifacts 文件系统）——流批参数、progress 实参、
 * 是否 publish、是否 fail、目录残留。
 *
 * <p>判定：执行预算的唯一值源是冻结列。放宽的全局配置不能把冻结 4096 缩到 2048；收紧的全局配置
 * 也不能把冻结 400/1024 放大到 5000/8192。超限失败必须 fail + 清理 .part，不发布截断文件。
 */
class ExportExecutionBudgetRunnerTest {

  private static final String TOKEN = "00000000-0000-0000-0000-000000000001";
  private static final String CELL = "x".repeat(3_000);

  @TempDir Path root;

  private final RoutingJson json = new RoutingJson(new ObjectMapper().findAndRegisterModules());
  private final PreviewRequest request =
      new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);
  private final ExecutionStamp stamp = new ExecutionStamp(1, 2, 3, 5L, Map.of());

  @Test void loosenedGlobalConfigCannotShrinkFrozenRowsAndBytes() throws Exception {
    Fixture fixture = fixture(500, 2_048, 1_000L, 4_096L, CELL);

    fixture.runner.run(1L);

    verify(fixture.stream).next(200, 1_000L); // 冻结行预算，不是全局 500
    verify(fixture.store).progress(eq(1L), eq(TOKEN), eq(1L), org.mockito.ArgumentMatchers.longThat(b -> b > 2_048L));
    verify(fixture.store).succeed(eq(1L), eq(TOKEN), anyString(), anyString());
    verify(fixture.store, never()).fail(anyLong(), anyString(), anyString());
    try (var files = Files.list(root)) {
      assertThat(files.toList()).hasSize(1); // 已发布 CSV，无 .part 残留
    }
  }

  @Test void tightenedGlobalConfigCannotWidenFrozenRowsAndBytes() throws Exception {
    Fixture fixture = fixture(5_000, 8_192, 400L, 1_024L, CELL);

    fixture.runner.run(1L);

    verify(fixture.stream).next(200, 400L); // 冻结行预算，不是全局 5000
    verify(fixture.store).fail(eq(1L), eq(TOKEN), org.mockito.ArgumentMatchers.contains("预算"));
    verify(fixture.store, never()).succeed(anyLong(), anyString(), anyString(), anyString());
    try (var files = Files.list(root)) {
      assertThat(files.toList()).isEmpty(); // 超限失败：退款由 store.fail 承担，.part 已删，不发布
    }
  }

  @Test void missingFrozenBudgetFailsClosedBeforeCreatingArtifacts() throws Exception {
    Fixture fixture = fixture(5_000, 8_192, null, null, CELL);

    fixture.runner.run(1L);

    verify(fixture.factory, never()).open(anyLong(), any(), any(), any());
    verify(fixture.store).fail(eq(1L), eq(TOKEN), org.mockito.ArgumentMatchers.contains("冻结"));
    try (var files = Files.list(root)) {
      assertThat(files.toList()).isEmpty();
    }
  }

  @Test void recoveredAttemptReclaimsTheAbandonedFilesBeforeReservingStorage() throws Exception {
    Fixture fixture = fixture(500, 4_096, 500L, 4_096L, CELL);
    fixture.job.setAttempts(2);
    String oldBase = "1-00000000-0000-0000-0000-000000000002";
    Files.writeString(root.resolve(oldBase + ".part"), "abandoned first attempt");

    fixture.runner.run(1L);

    verify(fixture.store).succeed(eq(1L), eq(TOKEN), eq("1-" + TOKEN + ".csv"), anyString());
    verify(fixture.store, never()).fail(anyLong(), anyString(), anyString());
    try (var files = Files.list(root)) {
      assertThat(files.map(path -> path.getFileName().toString()).toList()).containsExactly("1-" + TOKEN + ".csv");
    }
    assertThat(fixture.artifacts.reservedBytes()).isZero();
  }

  @Test void recoveryWithASupersededLeaseLeavesTheFilesAndDoesNotAuditFailure() throws Exception {
    Fixture fixture = fixture(500, 4_096, 500L, 4_096L, CELL);
    fixture.job.setAttempts(2);
    Path abandoned = root.resolve("1-00000000-0000-0000-0000-000000000002.part");
    Files.writeString(abandoned, "previous attempt");
    String failure = "任务已取消或执行租约失效";
    doThrow(new IllegalStateException(failure)).when(fixture.store).renew(1L, TOKEN);
    when(fixture.store.fail(1L, TOKEN, failure)).thenReturn(false);

    fixture.runner.run(1L);

    assertThat(Files.readString(abandoned)).isEqualTo("previous attempt");
    verify(fixture.store).fail(1L, TOKEN, failure);
    verifyNoInteractions(fixture.factory, fixture.audit);
  }

  /**
   * 疑问（JSON-WRITER R2）：JSON writer 的行级预检以 {@link IllegalArgumentException} 拒绝环引用时，
   * Runner 既有 {@code catch (Exception)} 是否真的置 FAILED、记失败审计、删除 `.part` 并释放预约。
   *
   * <p>mock 流让环值直接到达 writer（真实 DatasetStream 会先在逐行字节统计里失败，见 D02 README），
   * 因此本用例只证明 writer 拒绝之后的 Runner 终态，不宣称生产 cursor 能产生该输入。
   */
  @Test void recursiveJsonValueFailsTheJobWithAuditAndNoArtifact() throws Exception {
    Map<String, Object> cyclic = new LinkedHashMap<>();
    cyclic.put("self", cyclic);
    Fixture fixture = jsonFixture(cyclic);

    fixture.runner.run(1L);

    verify(fixture.store).fail(eq(1L), eq(TOKEN), org.mockito.ArgumentMatchers.contains("循环"));
    verify(fixture.audit)
        .record(
            eq("execution-budget-fixture"),
            eq("DATASET_EXPORT_FAILED"),
            eq("1"),
            org.mockito.ArgumentMatchers.contains("循环"));
    verify(fixture.store, never()).succeed(anyLong(), anyString(), anyString(), anyString());
    try (var files = Files.list(root)) {
      assertThat(files.toList()).isEmpty();
    }
    assertThat(fixture.artifacts.reservedBytes()).isZero();
  }

  /**
   * 疑问（JSON-WRITER R4）：JSON writer 的行级预检以 {@link IllegalArgumentException} 拒绝超深值时，
   * Runner 既有 {@code catch (Exception)} 是否真的置 FAILED、记失败审计、删除 `.part` 并释放预约。
   *
   * <p>mock 流把超深值直接交给 writer（真实 DatasetStream 不保证交付该反例，此处只证明 writer
   * 拒绝之后的 Runner 终态）。深度 161（根 1 + 单元格 160）恰超 R4 上限 160 一层。
   */
  @Test void tooDeepJsonValueFailsTheJobWithAuditAndNoArtifact() throws Exception {
    Fixture fixture = jsonFixture(nestedMaps(160));

    fixture.runner.run(1L);

    verify(fixture.store).fail(eq(1L), eq(TOKEN), org.mockito.ArgumentMatchers.contains("嵌套"));
    verify(fixture.audit)
        .record(
            eq("execution-budget-fixture"),
            eq("DATASET_EXPORT_FAILED"),
            eq("1"),
            org.mockito.ArgumentMatchers.contains("嵌套"));
    verify(fixture.store, never()).succeed(anyLong(), anyString(), anyString(), anyString());
    try (var files = Files.list(root)) {
      assertThat(files.toList()).isEmpty();
    }
    assertThat(fixture.artifacts.reservedBytes()).isZero();
  }

  private static Map<String, Object> nestedMaps(int depth) {
    Map<String, Object> current = new LinkedHashMap<>();
    current.put("leaf", 1);
    for (int level = 1; level < depth; level++) {
      Map<String, Object> parent = new LinkedHashMap<>();
      parent.put("n", current);
      current = parent;
    }
    return current;
  }

  private Fixture jsonFixture(Object value) throws Exception {
    return fixture(5_000, 8_192, 1_000L, 4_096L, "JSON", Map.of("name", value));
  }

  private Fixture fixture(long globalRows, long globalBytes, Long frozenRows, Long frozenBytes, String cell)
      throws Exception {
    return fixture(globalRows, globalBytes, frozenRows, frozenBytes, null, Map.of("name", cell));
  }

  private Fixture fixture(
      long globalRows,
      long globalBytes,
      Long frozenRows,
      Long frozenBytes,
      String format,
      Map<String, Object> row)
      throws Exception {
    DatasetJobStore store = mock(DatasetJobStore.class);
    DatasetStreamFactory factory = mock(DatasetStreamFactory.class);
    AuditService audit = mock(AuditService.class);
    ExecutionLimits limits = new ExecutionLimits(globalRows, globalBytes, 100_000, 3_600);
    long storageBytes = Math.max(globalBytes, frozenBytes == null ? 0 : frozenBytes);
    ExportArtifacts artifacts = new ExportArtifacts(root.toString(), storageBytes, limits);
    DatasetJobRunner runner =
        new DatasetJobRunner(store, factory, artifacts, mock(ExportPolicy.class), json, audit);

    DatasetJob job = new DatasetJob();
    job.setId(1L);
    job.setTenantId(7L);
    job.setGameId(1L);
    job.setOwner("execution-budget-fixture");
    job.setLeaseToken(TOKEN);
    job.setStartedAt(Instant.now());
    job.setAttempts(1);
    job.setSpecJson(json.write(new Spec(1, request, stamp)));
    job.setAllowedMaxRows(frozenRows);
    job.setAllowedMaxBytes(frozenBytes);
    job.setFormat(format);
    when(store.claim(1L)).thenReturn(job);
    when(store.fail(eq(1L), eq(TOKEN), anyString())).thenReturn(true);

    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(true);
    when(stream.next(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyLong()))
        .thenReturn(
            new DatasetStream.Batch(
                List.of(new Field("name", ValueType.STRING, true)),
                List.of(row),
                false,
                "execution-budget-fixture"));
    when(factory.open(eq(1L), any(), any(), any())).thenReturn(stream);
    return new Fixture(runner, store, factory, stream, audit, artifacts, job);
  }

  private record Fixture(
      DatasetJobRunner runner,
      DatasetJobStore store,
      DatasetStreamFactory factory,
      DatasetStream stream,
      AuditService audit,
      ExportArtifacts artifacts,
      DatasetJob job) {}
}
