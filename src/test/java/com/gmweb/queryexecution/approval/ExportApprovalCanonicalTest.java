package com.gmweb.queryexecution.approval;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 规范编码协议文档化测试（R5 §3.2/§3.6；任务卡四.1"人工可推导样本"）。
 *
 * <p>本类把字节语法固化为可核对样本：每段测试展示协议的一个切片并给出
 * 十六进制字节，独立于指纹计算路径。样本值均非敏感（无真实 owner/凭据）。
 */
class ExportApprovalCanonicalTest {

  private static final String HEX(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  /** 最小展示快照：与 ExportApprovalFingerprintTest 独立 oracle 同一构造。 */
  static ApprovalFactSnapshot minimalSnapshot() {
    return new ApprovalFactSnapshot(
        101L, "o", null, 11L, 3L, 41L,
        new ApprovalFactSnapshot.CanonicalQuery(
            Map.of(), List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of()),
        "p", ExportFormat.CSV, new ApprovalBudget(1000L, 2048L), "r", "v");
  }

  @Test
  void protocolPrefixAndTopRecordAreAsDocumented() {
    // 前缀：'s' "24:" "gmweb.export.approval.v1"（24 字节 UTF-8）
    // 顶层：'m' "14:" —— 14 个顶层字段（F1..F11，F2/F3/F8 各两项）
    byte[] encoded = new ApprovalCanonicalEncoder().encode(minimalSnapshot());
    String text = new String(encoded, StandardCharsets.UTF_8);
    assertThat(text).startsWith("s24:gmweb.export.approval.v1m14:");
    // 第一个字段名 'f' "11:" "F1.tenantId"（11 字节），随后 int 值 'i' "3:" "101"（载荷带字节长度）
    assertThat(text).startsWith("s24:gmweb.export.approval.v1m14:f11:F1.tenantIdi3:101");
    // F2.scheduleId 的 null 形态：'n' 显式特例无长度（与空串 's0:' 字节不同）
    assertThat(text).contains("f13:F2.scheduleIdn");
    // 布尔 F9：'b' "4:" "true"（R5 小写布尔文本 + 载荷长度）
    assertThat(text).contains("f19:F9.formatExecutableb4:true");
  }

  @Test
  void listAndMapCarryElementCounts() {
    // 空容器仍带计数：l0: / m0:；F5.fields 单元素列表 l1: s1:f（上下文已证）
    byte[] encoded = new ApprovalCanonicalEncoder().encode(minimalSnapshot());
    String text = new String(encoded, StandardCharsets.UTF_8);
    assertThat(text).contains("f9:F5.fieldsl1:s1:f");
    assertThat(text).contains("f10:F5.filtersl0:");
    assertThat(text).contains("f7:F5.sortl0:");
    assertThat(text).contains("f7:contextm0:");
    assertThat(text).contains("f17:F5.stamp.versionsm0:");
  }

  @Test
  void decimalBoolInstantAndNullEncodingsAreDistinct() {
    // 小数/布尔/时间/null 的标签先于内容；类型标签彼此不同
    var query = new ApprovalFactSnapshot.CanonicalQuery(
        Map.of(), List.of("f"),
        List.of(
            new ApprovalFactSnapshot.CanonicalFilter("a", "EQ",
                new CanonicalValue.OfDecimal(new java.math.BigDecimal("1.5")), null),
            new ApprovalFactSnapshot.CanonicalFilter("b", "EQ",
                new CanonicalValue.OfBool(true), null),
            new ApprovalFactSnapshot.CanonicalFilter("c", "EQ",
                new CanonicalValue.OfInstant(java.time.Instant.ofEpochMilli(5000)), null),
            new ApprovalFactSnapshot.CanonicalFilter("d", "IS_NULL", null, null)),
        List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of());
    byte[] encoded = new ApprovalCanonicalEncoder().encode(
        new ApprovalFactSnapshot(1L, "o", null, 1L, 1L, 1L, query, "p",
            ExportFormat.CSV, new ApprovalBudget(1L, 1024L), "r", "v"));
    String text = new String(encoded, StandardCharsets.UTF_8);
    assertThat(text).contains("d3:1.5"); // 小数 'd' + 载荷长度 + 规范平凡串
    assertThat(text).contains("b4:true"); // 布尔 'b' + 长度 + true/false 文本
    assertThat(text).contains("t4:5000"); // 时间 epochMilli + 载荷长度
    assertThat(text).contains("f5:valuen"); // 显式 null 值（field "value" + 'n' 特例）
  }

  @Test
  void mapKeysAreSortedByCanonicalBytesUnsignedLexicographic() {
    // key 按完整规范字节（'s' len ':' bytes）做无符号逐字节字典序，平台无关。
    // 长度十进制文本参与逐字节比较，因此排序不是"较短 key 排在前"：
    // 10 字节名 key 的编码 's' '1' '0' ':' ... 与 1 字节名 key 的 's' '1' ':' ...
    // 比较到第三字节 '0'(0x30) < ':'(0x3A)，前者排在前（javadoc 勘误后的准确说明）。
    // 插入顺序故意逆序，编码结果仍按 key 字节序。
    Map<String, CanonicalValue> context = new java.util.LinkedHashMap<>();
    context.put("zz", new CanonicalValue.OfInt(1L));
    context.put("a", new CanonicalValue.OfInt(2L));
    context.put("ab", new CanonicalValue.OfInt(3L));
    var query = new ApprovalFactSnapshot.CanonicalQuery(
        context, List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of());
    byte[] encoded = new ApprovalCanonicalEncoder().encode(
        new ApprovalFactSnapshot(1L, "o", null, 1L, 1L, 1L, query, "p",
            ExportFormat.CSV, new ApprovalBudget(1L, 1024L), "r", "v"));
    String text = new String(encoded, StandardCharsets.UTF_8);
    int a = text.indexOf("s1:ai1:2");
    int ab = text.indexOf("s2:abi1:3");
    int zz = text.indexOf("s2:zzi1:1");
    assertThat(a).isNotEqualTo(-1);
    assertThat(ab).isNotEqualTo(-1);
    assertThat(zz).isNotEqualTo(-1);
    assertThat(a).isLessThan(ab);
    assertThat(ab).isLessThan(zz);
    // 长度文本参与比较的对照：10 字节名 key 排在 1 字节名 key 之前
    Map<String, CanonicalValue> lengthOrder = new java.util.LinkedHashMap<>();
    lengthOrder.put("w", new CanonicalValue.OfInt(1L));
    lengthOrder.put("wwwwwwwwww", new CanonicalValue.OfInt(2L));
    var lengthQuery = new ApprovalFactSnapshot.CanonicalQuery(
        lengthOrder, List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of());
    byte[] lengthEncoded = new ApprovalCanonicalEncoder().encode(
        new ApprovalFactSnapshot(1L, "o", null, 1L, 1L, 1L, lengthQuery, "p",
            ExportFormat.CSV, new ApprovalBudget(1L, 1024L), "r", "v"));
    String lengthText = new String(lengthEncoded, StandardCharsets.UTF_8);
    int shortKey = lengthText.indexOf("s1:wi1:1");
    int longKey = lengthText.indexOf("s10:wwwwwwwwwwi1:2");
    assertThat(shortKey).isNotEqualTo(-1);
    assertThat(longKey).isNotEqualTo(-1);
    assertThat(longKey).isLessThan(shortKey);
  }

  @Test
  void decimalCanonicalizationIsValueBased() {
    // 数值等价小数同编码（R5 §3.6）：1.0 与 1.00 均为 'd1:1'；所有零（0.00、
    // -0.0）均为 'd1:0'；小数 1 与整数 1 仍由 'd'/'i' 标签区分
    var equalScaleQuery = new ApprovalFactSnapshot.CanonicalQuery(
        Map.of(), List.of("f"),
        List.of(
            new ApprovalFactSnapshot.CanonicalFilter("a", "EQ",
                new CanonicalValue.OfDecimal(new java.math.BigDecimal("1.0")), null),
            new ApprovalFactSnapshot.CanonicalFilter("b", "EQ",
                new CanonicalValue.OfDecimal(new java.math.BigDecimal("1.00")), null)),
        List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of());
    String equalText = encodedText(equalScaleQuery);
    assertThat(equalText).contains("d1:1");
    assertThat(equalText).doesNotContain("1.0").doesNotContain("1.00");
    var zerosQuery = new ApprovalFactSnapshot.CanonicalQuery(
        Map.of(), List.of("f"),
        List.of(
            new ApprovalFactSnapshot.CanonicalFilter("a", "EQ",
                new CanonicalValue.OfDecimal(new java.math.BigDecimal("0.00")), null),
            new ApprovalFactSnapshot.CanonicalFilter("b", "EQ",
                new CanonicalValue.OfDecimal(new java.math.BigDecimal("-0.0")), null)),
        List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of());
    String zerosText = encodedText(zerosQuery);
    assertThat(zerosText).contains("d1:0");
    assertThat(zerosText).doesNotContain("0.00").doesNotContain("-0.0");
    // 小数与整数字节不同：同一最小快照中整数 1 编码为 'i1:1'，小数 1 为 'd1:1'
    assertThat(equalText).contains("i1:1").contains("d1:1");
  }

  private static String encodedText(ApprovalFactSnapshot.CanonicalQuery query) {
    byte[] encoded = new ApprovalCanonicalEncoder().encode(
        new ApprovalFactSnapshot(1L, "o", null, 1L, 1L, 1L, query, "p",
            ExportFormat.CSV, new ApprovalBudget(1L, 1024L), "r", "v"));
    return new String(encoded, StandardCharsets.UTF_8);
  }

  @Test
  void multisetElementsAreSortedAndDuplicatesRetained() {
    // 多重集：元素完整编码后排序，重复保留（'x' 标签 + 计数）
    var multiset = new CanonicalValue.OfMultiset(List.of(
        new CanonicalValue.OfString("b"),
        new CanonicalValue.OfString("a"),
        new CanonicalValue.OfString("a")));
    var query = new ApprovalFactSnapshot.CanonicalQuery(
        Map.of(), List.of("f"),
        List.of(new ApprovalFactSnapshot.CanonicalFilter("f", "EQ", multiset, null)),
        List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of());
    byte[] encoded = new ApprovalCanonicalEncoder().encode(
        new ApprovalFactSnapshot(1L, "o", null, 1L, 1L, 1L, query, "p",
            ExportFormat.CSV, new ApprovalBudget(1L, 1024L), "r", "v"));
    String text = new String(encoded, StandardCharsets.UTF_8);
    assertThat(text).contains("x3:s1:as1:as1:b");
  }

  @Test
  void exactHexSampleForOneScalarString() {
    // 人工可推导十六进制样本（协议说明的独立核对材料）：
    // 字符串 "AB" 的编码 = 73 32 3a 41 42（'s' "2:" 'A' 'B'）
    var query = new ApprovalFactSnapshot.CanonicalQuery(
        Map.of(), List.of("AB"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of());
    byte[] encoded = new ApprovalCanonicalEncoder().encode(
        new ApprovalFactSnapshot(1L, "o", null, 1L, 1L, 1L, query, "p",
            ExportFormat.CSV, new ApprovalBudget(1L, 1024L), "r", "v"));
    String text = new String(encoded, StandardCharsets.UTF_8);
    assertThat(text).contains("s2:AB");
    // 找到该子串并核对十六进制
    int index = text.indexOf("s2:AB");
    assertThat(index).isNotEqualTo(-1);
    String hex = HEX(encoded);
    assertThat(hex).contains("73323a4142");
  }

  @Test
  void domainPrefixIsolatesFromLegacyEncodings() {
    // 域前缀与旧链 canonicalRequest（q:/f:/a: 行前缀）和缓存键完全不同：
    // 本协议以 "s24:gmweb.export.approval.v1" 开头，不与任何旧编码共享前缀。
    byte[] encoded = new ApprovalCanonicalEncoder().encode(minimalSnapshot());
    assertThat(encoded)
        .startsWith("s24:gmweb.export.approval.v1".getBytes(StandardCharsets.UTF_8));
    assertThat(new String(encoded, StandardCharsets.UTF_8))
        .doesNotStartWith("q:")
        .doesNotStartWith("preview");
  }
}
