package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.queryexecution.approval.ExportFormat;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SharedExportStorageBudgetTest {
  private static final long CAP = 12_288;
  private static final long RESERVATION = 8_192;
  private static final ExecutionLimits LIMITS = new ExecutionLimits(1_000, RESERVATION, 100_000, 3_600);

  @TempDir Path temp;

  @Test void twoJvmWorkersShareReservationsAndRecoverAfterExit() throws Exception {
    Path root = temp.resolve("artifacts");
    var artifacts = artifacts(root, CAP);
    var worker = startWorker(root);
    try (var output = new BufferedReader(new InputStreamReader(worker.getInputStream()))) {
      try {
        var ready = CompletableFuture.supplyAsync(() -> readLine(output));
        assertThat(ready.get(20, TimeUnit.SECONDS)).isEqualTo("READY");
        assertThatThrownBy(() -> artifacts.create(2, token(), RESERVATION))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("空间不足");
      } finally {
        worker.destroyForcibly();
        assertThat(worker.waitFor(10, TimeUnit.SECONDS)).isTrue();
      }
    }

    // Process exit releases the lease, while the abandoned bytes still use disk capacity.
    assertThatThrownBy(() -> artifacts.create(3, token(), CAP))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("空间不足");
    try (var replacement = reserveAfterCrash(artifacts)) {
      assertThat(replacement.bytes()).isPositive();
    }
    try (var files = Files.list(root.resolve(".export-reservations"))) {
      assertThat(files.filter(path -> path.getFileName().toString().endsWith(".lease"))).isEmpty();
    }
    try (var files = Files.list(root)) {
      assertThat(files.filter(path -> path.getFileName().toString().endsWith(".part"))).hasSize(1);
    }
  }

  @Test void peersUseTheSameBudgetForCsvAndJsonAndCanReadPublishedFiles() throws Exception {
    Path root = temp.resolve("artifacts");
    var first = artifacts(root, CAP);
    var peer = artifacts(root, CAP);
    assertThatThrownBy(() -> artifacts(root, CAP + 1))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("预算");

    try (var writer = first.create(1, token(), RESERVATION, ExportFormat.JSON)) {
      assertThatThrownBy(() -> peer.create(2, token(), RESERVATION))
          .isInstanceOf(IllegalStateException.class).hasMessageContaining("空间不足");
    }
    String key;
    try (var writer = peer.create(2, token(), RESERVATION)) {
      writer.row(List.of("shared"));
      key = writer.publish();
    }
    try (var input = first.open(key)) {
      assertThat(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).contains("shared");
    }
    assertThatThrownBy(() -> first.create(3, token(), CAP))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("空间不足");
  }

  private static Process startWorker(Path root) throws Exception {
    String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
    String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
        "-cp", classpath, SharedExportStorageBudgetTest.class.getName(), root.toString())
        .redirectError(root.getParent().resolve("worker-stderr.log").toFile()).start();
  }

  private static ExportArtifacts.Writer reserveAfterCrash(ExportArtifacts artifacts) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    for (;;) {
      try {
        return artifacts.create(3, token(), RESERVATION);
      } catch (IllegalStateException pendingOsCleanup) {
        if (System.nanoTime() >= deadline) throw pendingOsCleanup;
        Thread.sleep(50);
      }
    }
  }

  private static String readLine(BufferedReader reader) {
    try {
      return reader.readLine();
    } catch (java.io.IOException failure) {
      throw new java.io.UncheckedIOException(failure);
    }
  }

  public static void main(String[] arguments) throws Exception {
    var artifacts = artifacts(Path.of(arguments[0]), CAP);
    try (var writer = artifacts.create(1, token(), RESERVATION)) {
      writer.row(List.of("worker wrote this before exiting"));
      System.out.println("READY");
      System.in.read();
    }
  }

  private static ExportArtifacts artifacts(Path root, long cap) throws Exception {
    return new ExportArtifacts(root.toString(), cap, 1_048_576, LIMITS, true);
  }

  private static String token() {
    return UUID.randomUUID().toString();
  }
}
