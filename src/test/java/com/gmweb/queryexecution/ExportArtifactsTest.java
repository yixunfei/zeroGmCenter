package com.gmweb.queryexecution;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class ExportArtifactsTest {
  @TempDir Path root;
  @Test void budgetFailureDeletesPartialFileAndReturnsSpaceReservation() throws Exception {
    var artifacts = new ExportArtifacts(root.toString(), 1024, new ExecutionLimits(100, 1024, 1000, 60));
    try (var writer = artifacts.create(1, UUID.randomUUID().toString(), 1024)) {
      assertThatThrownBy(() -> artifacts.create(2, UUID.randomUUID().toString(), 1024)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> writer.row(List.of("x".repeat(2000)))).isInstanceOf(IllegalArgumentException.class);
    }
    try (var files = Files.list(root)) { assertThat(files).isEmpty(); }
    try (var writer = artifacts.create(3, UUID.randomUUID().toString(), 1024)) {
      writer.row(Arrays.asList(" =SUM(1,2)", "\tformula", "a\"b", null));
      String key = writer.publish();
      assertThat(Files.readString(root.resolve(key))).isEqualTo("\ufeff\"' =SUM(1,2)\",\"'\tformula\",\"a\"\"b\",\"\"\r\n");
      assertThatThrownBy(() -> artifacts.open("../../secrets/password")).isInstanceOf(IllegalArgumentException.class);
    }
  }
}
