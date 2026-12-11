package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 疑问（H20-EXPORT-APPROVAL-EXECUTION-BUDGET / R1，R5 §4.3.1）：预约与释放是否使用同一不可变
 * reservedAmount（任务冻结字节），还是继续读取全局 ExecutionLimits？
 *
 * <p>最小用例：全局 8192 字节下同时创建冻结 2048 与 8192 的两个 Writer（两任务预算不同）；
 * 构造失败与重复 close 各一次。证据类型：受控单元（真实文件系统）+ 预约账本实读。
 *
 * <p>判定：每实例只按自己的冻结值预约/释放一次，账本永不为负；配置不参与释放量。
 */
class ExportArtifactsReservationTest {
  @TempDir Path root;

  private final ExecutionLimits limits = new ExecutionLimits(1_000, 8_192, 100_000, 3_600);

  @Test void reservationAndReleaseUseEachTaskFrozenAmount() throws Exception {
    var artifacts = new ExportArtifacts(root.toString(), 102_400, limits);
    String tokenA = UUID.randomUUID().toString();
    String tokenB = UUID.randomUUID().toString();

    var writerA = artifacts.create(1, tokenA, 2_048);
    assertThat(artifacts.reservedBytes()).isEqualTo(2_048); // 冻结值，不是全局 8192
    var writerB = artifacts.create(2, tokenB, 8_192);
    assertThat(artifacts.reservedBytes()).isEqualTo(10_240); // 两任务各按自己的冻结值

    writerA.close();
    assertThat(artifacts.reservedBytes()).isEqualTo(8_192);
    writerA.close(); // 重复 close：同量、幂等、不产生负预约
    assertThat(artifacts.reservedBytes()).isEqualTo(8_192);

    writerB.close();
    assertThat(artifacts.reservedBytes()).isZero();
  }

  @Test void writerConstructionFailureReleasesTheReservationExactlyOnce() throws Exception {
    var artifacts = new ExportArtifacts(root.toString(), 102_400, limits);
    String token = UUID.randomUUID().toString();
    Files.createFile(root.resolve("3-" + token + ".part")); // 让 CREATE_NEW 失败

    assertThatThrownBy(() -> artifacts.create(3, token, 2_048)).isInstanceOf(IOException.class);
    assertThat(artifacts.reservedBytes()).isZero(); // 只回退一次，不为负

    try (var writer = artifacts.create(4, UUID.randomUUID().toString(), 4_096)) {
      assertThat(artifacts.reservedBytes()).isEqualTo(4_096);
    }
    assertThat(artifacts.reservedBytes()).isZero();
  }

  @Test void writerByteCheckUsesItsOwnFrozenBudgetNotGlobalConfig() throws Exception {
    var narrowGlobal =
        new ExportArtifacts(
            root.resolve("narrow").toString(), 102_400, new ExecutionLimits(1_000, 1_024, 100_000, 3_600));
    try (var writer = narrowGlobal.create(5, UUID.randomUUID().toString(), 4_096)) {
      writer.row(List.of("x".repeat(2_000))); // 全局 1024 会拒绝；冻结 4096 允许
      assertThat(writer.bytes()).isGreaterThan(2_000L);
      writer.publish();
    }

    var wideGlobal =
        new ExportArtifacts(
            root.resolve("wide").toString(), 102_400, new ExecutionLimits(1_000, 8_192, 100_000, 3_600));
    try (var writer = wideGlobal.create(6, UUID.randomUUID().toString(), 1_024)) {
      assertThatThrownBy(() -> writer.row(List.of("y".repeat(2_000))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("预算"); // 全局 8192 会放行；冻结 1024 才是上界
    }
  }

  @Test void reclaimHandlesRenameAndKeepsReferencedAndLaterFiles() throws Exception {
    var artifacts = new ExportArtifacts(root.toString(), 102_400, limits);
    String token = UUID.randomUUID().toString();
    String prior = "7-" + UUID.randomUUID();
    String referenced = "7-" + UUID.randomUUID() + ".json";
    Path staged = Files.createFile(root.resolve(prior + ".part"));
    Path renamed = root.resolve(prior + ".csv");
    Path current = Files.createFile(root.resolve("7-" + token + ".part"));
    Path otherJob = Files.createFile(root.resolve("70-" + UUID.randomUUID() + ".part"));
    Path published = Files.createFile(root.resolve(referenced));
    Path later = root.resolve("7-" + UUID.randomUUID() + ".part");

    artifacts.reclaimAbandonedAttempts(7, token, referenced, () -> {
      try {
        Files.move(staged, renamed);
        Files.createFile(later);
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    });

    try (var files = Files.list(root)) {
      assertThat(files.toList()).containsExactlyInAnyOrder(current, otherJob, published, later);
    }
  }
}
