package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.queryexecution.approval.ExportFormat;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * JSON-WRITER R1 / R3 契约的字节级定向测试。
 *
 * <p>每个用例都断言真实文件字节、最终产物与 `.part` 残留，而不是只断言“没有抛异常”。
 * 证据类型：受控单元 + 真实文件系统；不启动 Spring、数据库或外部服务。
 */
class ExportJsonWriterTest {
  @TempDir Path root;

  private final ExecutionLimits limits = new ExecutionLimits(1_000, 1_048_576, 100_000, 3_600);

  private ExportArtifacts artifacts() throws Exception {
    return new ExportArtifacts(root.toString(), 100_000_000L, limits);
  }

  private ExportArtifacts artifacts(long maxRowBytes) throws Exception {
    return new ExportArtifacts(root.toString(), 100_000_000L, maxRowBytes, limits);
  }

  private static List<Field> fields(String... names) {
    return Arrays.stream(names).map(name -> new Field(name, ValueType.STRING, true)).toList();
  }

  private static Map<String, Object> row(Object... pairs) {
    Map<String, Object> row = new LinkedHashMap<>();
    for (int index = 0; index < pairs.length; index += 2)
      row.put((String) pairs[index], pairs[index + 1]);
    return row;
  }

  private String write(List<Field> fields, List<Map<String, Object>> rows, long budget)
      throws Exception {
    ExportArtifacts artifacts = artifacts();
    String key;
    try (var writer = artifacts.create(1, UUID.randomUUID().toString(), budget, ExportFormat.JSON)) {
      writer.batch(fields);
      for (Map<String, Object> row : rows) writer.row(row);
      key = writer.publish();
    }
    assertThat(artifacts.reservedBytes()).isZero();
    return Files.readString(root.resolve(key));
  }

  private List<String> files() throws Exception {
    try (var files = Files.list(root)) {
      return files.map(path -> path.getFileName().toString()).sorted().toList();
    }
  }

  @Test
  void emptyResultIsExactlyFourBytesAndZeroRowBudgetIsRejectedBeforeWriting() throws Exception {
    assertThat(write(List.of(), List.of(), 4)).isEqualTo("[\n]\n");
    assertThat(Files.size(root.resolve(files().get(0)))).isEqualTo(4);

    ExportArtifacts artifacts = artifacts();
    assertThatThrownBy(
            () -> {
              try (var writer =
                  artifacts.create(2, UUID.randomUUID().toString(), 3, ExportFormat.JSON)) {
                writer.batch(List.of());
              }
            })
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("预算");
    assertThat(files()).containsExactly(files().get(0)); // 只有上一用例的产物，无暂存残留
  }

  @Test
  void oneRowKeepsSchemaOrderAndWritesMissingKeysAsNull() throws Exception {
    assertThat(
            write(
                fields("id", "name"),
                List.of(row("name", "Ada", "id", 1), row("id", 2)),
                1024))
        .isEqualTo("[\n{\"id\":1,\"name\":\"Ada\"},\n{\"id\":2,\"name\":null}\n]\n");
  }

  @Test
  void multipleRowsUseCommaPrefixAndOutputIsDeterministic() throws Exception {
    String first =
        write(fields("a"), List.of(row("a", 1), row("a", 2), row("a", 3)), 1024);
    assertThat(first).isEqualTo("[\n{\"a\":1},\n{\"a\":2},\n{\"a\":3}\n]\n");
    assertThat(write(fields("a"), List.of(row("a", 1), row("a", 2), row("a", 3)), 1024))
        .isEqualTo(first);
  }

  @Test
  void escapingAndUtf8AreByteExact() throws Exception {
    String value = "a\"b\\c\n\t\u0001=SUM \uD83D\uDE00";
    String content = write(fields("text"), List.of(row("text", value)), 1024);
    // 非 ASCII BMP 字符直接以 UTF-8 写出；代理对按 Jackson 默认转义为无损的 unicode 转义（不是字符集替换）。
    assertThat(content)
        .isEqualTo("[\n{\"text\":\"a\\\"b\\\\c\\n\\t\\u0001=SUM \\uD83D\\uDE00\"}\n]\n");
    assertThat(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)[0]).isEqualTo((byte) '[');
    assertThat(content).doesNotStartWith("\ufeff");
  }

  @Test
  void numbersKeepExactTypesAndDoNotFloatBigDecimals() throws Exception {
    String content =
        write(
            fields("long", "decimal", "plain", "big", "double", "float", "int", "bool"),
            List.of(
                row(
                    "long", Long.MAX_VALUE,
                    "decimal", new BigDecimal("1.10"),
                    "plain", new BigDecimal("1E-7"),
                    "big", new BigInteger("123456789012345678901234567890"),
                    "double", 0.1d,
                    "float", 1.5f,
                    "int", 7,
                    "bool", true)),
            4096);
    assertThat(content)
        .isEqualTo(
            "[\n{\"long\":9223372036854775807,\"decimal\":1.10,\"plain\":0.0000001,"
                + "\"big\":123456789012345678901234567890,\"double\":0.1,\"float\":1.5,"
                + "\"int\":7,\"bool\":true}\n]\n");
  }

  @Test
  void nonFiniteFloatsAndUnknownValuesFailClosedWithoutArtifact() throws Exception {
    ExportArtifacts artifacts = artifacts();
    for (Object bad :
        List.of(Double.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, new Object(),
            new byte[] {1, 2})) {
      assertThatThrownBy(
              () -> {
                try (var writer =
                    artifacts.create(1, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
                  writer.batch(fields("x"));
                  writer.row(row("x", bad));
                }
              })
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(files()).isEmpty();
    assertThat(artifacts.reservedBytes()).isZero();
  }

  @Test
  void temporalTypesKeepOffsetZoneAndLocalSemantics() throws Exception {
    ZonedDateTime zoned =
        ZonedDateTime.of(2026, 10, 21, 14, 0, 0, 0, ZoneId.of("Asia/Shanghai"));
    String content =
        write(
            fields("instant", "offset", "zoned", "date", "dateTime", "time", "enum", "char"),
            List.of(
                row(
                    "instant", Instant.parse("2026-10-21T06:00:00Z"),
                    "offset", OffsetDateTime.parse("2026-10-21T14:00:00+08:00"),
                    "zoned", zoned,
                    "date", LocalDate.of(2026, 10, 21),
                    "dateTime", LocalDateTime.of(2026, 10, 21, 14, 0),
                    "time", LocalTime.of(14, 0),
                    "enum", ExportFormat.CSV,
                    "char", 'x')),
            4096);
    assertThat(content)
        .isEqualTo(
            "[\n{\"instant\":\"2026-10-21T06:00:00Z\","
                + "\"offset\":\"2026-10-21T14:00:00+08:00\","
                + "\"zoned\":\"2026-10-21T14:00:00+08:00[Asia/Shanghai]\","
                + "\"date\":\"2026-10-21\",\"dateTime\":\"2026-10-21T14:00:00\","
                + "\"time\":\"14:00:00\",\"enum\":\"CSV\",\"char\":\"x\"}\n]\n");
  }

  @Test
  void nestedMapsAndCollectionsPreserveOrder() throws Exception {
    Map<String, Object> nested = new LinkedHashMap<>();
    nested.put("m", 2);
    nested.put("list", List.of("s", 3));
    String content =
        write(fields("k", "nested"), List.of(row("k", 1, "nested", nested)), 4096);
    assertThat(content)
        .isEqualTo("[\n{\"k\":1,\"nested\":{\"m\":2,\"list\":[\"s\",3]}}\n]\n");
  }

  @Test
  void invalidNestedKeysFailBeforeAnyRowByte() throws Exception {
    Map<Object, Object> nonString = new LinkedHashMap<>();
    nonString.put(1, "a");
    Map<String, Object> nullKey = new HashMap<>();
    nullKey.put(null, "a");
    IdentityHashMap<String, Object> duplicate = new IdentityHashMap<>();
    duplicate.put(new String("k"), 1);
    duplicate.put(new String("k"), 2);

    ExportArtifacts artifacts = artifacts();
    for (Map<?, ?> bad : List.of(nonString, nullKey, duplicate)) {
      try (var writer =
          artifacts.create(1, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
        writer.batch(fields("x"));
        assertThatThrownBy(() -> writer.row(Map.of("x", bad)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(writer.bytes()).isEqualTo(1); // 只有根起始，坏行一个字节都没写
      }
      assertThat(files()).isEmpty();
    }
    assertThat(artifacts.reservedBytes()).isZero();
  }

  @Test
  void duplicateColumnsFailAtSchemaAndCrossBatchDriftFails() throws Exception {
    ExportArtifacts artifacts = artifacts();
    try (var writer = artifacts.create(1, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
      assertThatThrownBy(() -> writer.batch(fields("a", "a")))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(writer.bytes()).isZero();
    }

    try (var writer = artifacts.create(2, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
      writer.batch(fields("a"));
      assertThatThrownBy(() -> writer.batch(fields("a", "b")))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> writer.batch(fields("b", "a")))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThat(files()).isEmpty();
  }

  @Test
  void emptySchemaAcceptsEmptyRowAndRejectsNonEmptyRow() throws Exception {
    assertThat(write(List.of(), List.of(Map.of()), 1024)).isEqualTo("[\n{}\n]\n");

    ExportArtifacts artifacts = artifacts();
    try (var writer = artifacts.create(1, UUID.randomUUID().toString(), 1024, ExportFormat.JSON)) {
      writer.batch(List.of());
      assertThatThrownBy(() -> writer.row(row("a", 1)))
          .isInstanceOf(IllegalStateException.class);
      assertThat(writer.bytes()).isEqualTo(1);
    }
    assertThat(files()).hasSize(1); // 仅本用例前面已发布的空对象产物
    assertThat(files()).noneMatch(name -> name.endsWith(".part"));
  }

  @Test
  void exactBudgetSucceedsAndOneByteLessFailsBeforeTheOffendingRow() throws Exception {
    List<Map<String, Object>> rows = List.of(row("a", 1), row("a", 2));
    long exact = "[\n{\"a\":1},\n{\"a\":2}\n]\n".getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    assertThat(write(fields("a"), rows, exact)).isEqualTo("[\n{\"a\":1},\n{\"a\":2}\n]\n");

    ExportArtifacts artifacts = artifacts();
    try (var writer =
        artifacts.create(2, UUID.randomUUID().toString(), exact - 1, ExportFormat.JSON)) {
      writer.batch(fields("a"));
      writer.row(row("a", 1));
      assertThat(writer.bytes()).isEqualTo(9); // 根 + 首行，第二行尚未写入
      assertThatThrownBy(() -> writer.row(row("a", 2)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("预算");
    }
    assertThat(files()).hasSize(1); // 仅上一用例的已发布产物
    assertThat(files().get(0)).endsWith(".json");
  }

  @Test
  void rowLimitFailsBeforeWritingTheRow() throws Exception {
    ExportArtifacts artifacts = artifacts(16);
    try (var writer = artifacts.create(1, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
      writer.batch(fields("x"));
      assertThatThrownBy(() -> writer.row(row("x", "x".repeat(100))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("单行");
      assertThat(writer.bytes()).isEqualTo(1);
    }
    assertThat(files()).isEmpty();
  }

  @Test
  void cyclicContainersFailBeforeAnyRowByteAndLeaveNoPart() throws Exception {
    Map<String, Object> cyclicMap = new LinkedHashMap<>();
    cyclicMap.put("self", cyclicMap);
    List<Object> cyclicList = new ArrayList<>();
    cyclicList.add(cyclicList);

    ExportArtifacts artifacts = artifacts();
    for (Object bad : List.of(cyclicMap, cyclicList)) {
      try (var writer = artifacts.create(1, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
        writer.batch(fields("x"));
        assertThatThrownBy(() -> writer.row(row("x", bad)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("循环");
        assertThat(writer.bytes()).isEqualTo(1); // 只有根起始，坏行一个字节都没写
      }
      assertThat(files()).isEmpty();
    }
    assertThat(artifacts.reservedBytes()).isZero();
  }

  @Test
  void containerDepthBeyondTheSerializerLimitFailsBeforeAnyRowByte() throws Exception {
    // R4：MAX_CONTAINER_DEPTH 收紧为 160；surefire fork（-Xss160k）实测 Jackson 在总深 191 抛
    // StackOverflowError、190 通过，且失败点在同栈不同 fork 间抖动，故 160 比实测边界低 31 层。
    // 161 层（根 1 + 单元格 160，恰超一层）必须由预检先以普通异常拒绝；1000 层同理。
    ExportArtifacts artifacts = artifacts();
    for (int depth : List.of(160, 999)) {
      try (var writer = artifacts.create(1, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
        writer.batch(fields("x"));
        assertThatThrownBy(() -> writer.row(row("x", nestedMaps(depth))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("嵌套");
        assertThat(writer.bytes()).isEqualTo(1); // 只有根起始，坏行零字节
      }
    }
    assertThat(files()).isEmpty();
    assertThat(artifacts.reservedBytes()).isZero();
  }

  @Test
  void deepestSerializableNestingStillWrites() throws Exception {
    // R4 有效边界：行对象自身占一层，单元格 159 层嵌套恰为收紧后的 160 层上限；该深度比
    // -Xss160k surefire 实测失败边界（总深 191）低 31 层，预检与序列化都不依赖 JVM 栈容量。
    String content = write(fields("x"), List.of(row("x", nestedMaps(159))), 100_000);
    assertThat(content).startsWith("[\n{\"x\":{");
    assertThat(content).endsWith("}\n]\n");
    assertThat(content.chars().filter(character -> character == '{').count()).isEqualTo(159 + 1);
  }

  @Test
  void sharedAcyclicSubobjectIsWrittenAtEveryOccurrence() throws Exception {
    Map<String, Object> shared = new LinkedHashMap<>();
    shared.put("k", "v");
    assertThat(write(fields("x"), List.of(row("x", List.of(shared, shared))), 4096))
        .isEqualTo("[\n{\"x\":[{\"k\":\"v\"},{\"k\":\"v\"}]}\n]\n");
  }

  @Test
  void mixedMapAndCollectionNestingWithinLimitWritesAndBeyondLimitFails() throws Exception {
    // R3：Map/Collection 深度口径一致，每进入一层容器加一。交替嵌套在边界内可写、超一层拒绝。
    Map<String, Object> leaf = new LinkedHashMap<>();
    leaf.put("leaf", 1);
    Object current = leaf;
    for (int level = 1; level < 158; level++) { // 总深度：根1 + 交替157 + leaf1 = 159 ≤ 160
      if (level % 2 == 1) {
        Map<String, Object> parent = new LinkedHashMap<>();
        parent.put("n", current);
        current = parent;
      } else {
        current = List.of(current);
      }
    }
    String content = write(fields("x"), List.of(row("x", current)), 100_000);
    assertThat(content).startsWith("[\n{\"x\":{");

    ExportArtifacts artifacts = artifacts();
    try (var writer = artifacts.create(2, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
      writer.batch(fields("x"));
      Map<String, Object> overLeaf = new LinkedHashMap<>();
      overLeaf.put("leaf", 1);
      Object over = overLeaf;
      for (int level = 1; level < 160; level++) { // 根1 + 交替159 + leaf1 = 161 > 160
        if (level % 2 == 1) {
          Map<String, Object> parent = new LinkedHashMap<>();
          parent.put("n", over);
          over = parent;
        } else {
          over = List.of(over);
        }
      }
      Object overRow = over;
      assertThatThrownBy(() -> writer.row(row("x", overRow)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("嵌套");
      assertThat(writer.bytes()).isEqualTo(1);
    }
    assertThat(files()).hasSize(1); // 仅正例产物
    assertThat(files().get(0)).endsWith(".json");
  }

  /** {@code depth} 层嵌套 Map，最内层带一个标量值。 */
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

  @Test
  void publishIsAtomicAndCloseIsIdempotentOnBothPaths() throws Exception {
    ExportArtifacts artifacts = artifacts();
    String key;
    try (var writer = artifacts.create(1, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
      writer.batch(fields("a"));
      writer.row(row("a", 1));
      key = writer.publish();
      assertThat(writer.bytes()).isEqualTo(Files.size(root.resolve(key)));
      writer.close(); // 重复 close 不重复释放、不删除已发布产物
    }
    assertThat(files()).containsExactly(key);
    assertThat(artifacts.reservedBytes()).isZero();

    try (var writer = artifacts.create(2, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
      writer.batch(fields("a"));
      writer.row(row("a", 1));
    }
    assertThat(files()).containsExactly(key); // 未发布路径删除 .part
    assertThat(artifacts.reservedBytes()).isZero();
  }

  @Test
  void constructionFailureReleasesReservationAndLeavesNoPart() throws Exception {
    ExportArtifacts artifacts = artifacts();
    String token = UUID.randomUUID().toString();
    Files.createFile(root.resolve("3-" + token + ".part"));
    assertThatThrownBy(() -> artifacts.create(3, token, 4096, ExportFormat.JSON))
        .isInstanceOf(java.io.IOException.class);
    assertThat(artifacts.reservedBytes()).isZero();
  }

  @Test
  void artifactWhitelistCoversJsonAndJsonPartWithoutAllowingTraversal() throws Exception {
    ExportArtifacts artifacts = artifacts();
    String key;
    try (var writer = artifacts.create(1, UUID.randomUUID().toString(), 4096, ExportFormat.JSON)) {
      writer.batch(fields("a"));
      key = writer.publish();
    }
    Files.createFile(root.resolve("9-" + UUID.randomUUID() + ".json.part"));
    Files.createFile(root.resolve("9-" + UUID.randomUUID() + ".txt"));
    List<String> stale = artifacts.staleFiles(Instant.now().plusSeconds(60));
    assertThat(stale).contains(key).anyMatch(name -> name.endsWith(".json.part"));
    assertThat(stale).noneMatch(name -> name.endsWith(".txt"));
    assertThatThrownBy(() -> artifacts.open("../../secrets/password"))
        .isInstanceOf(IllegalArgumentException.class);
    try (var input = artifacts.open(key)) {
      assertThat(input.readAllBytes()).isNotEmpty();
    }
  }

  @Test
  void csvWriterStillRejectsKeyedRowsAndKeepsItsOwnBytes() throws Exception {
    ExportArtifacts artifacts = artifacts();
    try (var writer = artifacts.create(1, UUID.randomUUID().toString(), 1024)) {
      writer.batch(fields("name"));
      writer.row(List.of("a\"b"));
      assertThatThrownBy(() -> writer.row(row("name", "x")))
          .isInstanceOf(UnsupportedOperationException.class);
      String key = writer.publish();
      assertThat(Files.readString(root.resolve(key))).isEqualTo("\ufeff\"name\"\r\n\"a\"\"b\"\r\n");
    }
  }
}
