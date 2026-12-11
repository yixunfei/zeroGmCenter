package com.gmweb.queryexecution.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.queryexecution.ExecutionLimits;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 审批摘要 v1 严格 codec 与受理投影的定向组件测试（H20-EXPORT-APPROVAL-HTTP-SUMMARY / R1）。
 *
 * <p>覆盖任务卡要求的正例（EXACT/UPPER_BOUND/UNKNOWN、NONE_REQUIRED、敏感字段、计划代发、
 * 展示上界取 min(冻结预算, 受理时上限)）与反例（非法 JSON、未知 schema、未知枚举、额外字段、
 * 缺字段、负值、Known/UNKNOWN 数值形态错配、原因重复、超长、尾随内容、重复键）；
 * 并以记录组件集合证明摘要不在指纹输入模型中。不涉及 HTTP、数据库或配置读取。
 */
class ApprovalSummaryCodecTest {

  private static final ExecutionLimits LIMITS = new ExecutionLimits(500, 4096, 600, 86400);

  // ---- 投影（纯函数） ----

  @Test
  void unknownAxesProjectToDisplayUpperBoundOfMinBudgetAndLimits() {
    ApprovalFacts facts =
        facts(
            SizeEstimate.unknown(),
            SizeEstimate.unknown(),
            FieldExportProfile.CLEAN,
            ScopeCategory.SELF_SINGLE_GAME);
    ApprovalDecision decision =
        ApprovalDecision.required(
            List.of(ApprovalReason.SIZE_UNKNOWN, ApprovalReason.SCOPE_REQUIRES_APPROVAL),
            new ApprovalBudget(400, 2048));

    ApprovalSummary summary = ApprovalSummaryProjector.project(facts, decision, LIMITS);

    assertThat(summary.estimateRows().kind()).isEqualTo(ApprovalSummary.Kind.UNKNOWN);
    assertThat(summary.estimateRows().value()).isNull();
    // min(冻结 400, 受理时上限 500) 与 min(冻结 2048, 受理时上限 4096)：两轴各取自身，不混算。
    assertThat(summary.estimateRows().displayUpper()).isEqualTo(400);
    assertThat(summary.estimateBytes().kind()).isEqualTo(ApprovalSummary.Kind.UNKNOWN);
    assertThat(summary.estimateBytes().value()).isNull();
    assertThat(summary.estimateBytes().displayUpper()).isEqualTo(2048);
    assertThat(summary.reasons())
        .containsExactly(ApprovalReason.SIZE_UNKNOWN, ApprovalReason.SCOPE_REQUIRES_APPROVAL);
  }

  @Test
  void exactAndUpperBoundKeepValueAndIgnoreBudgetForDisplayUpper() {
    ApprovalFacts facts =
        facts(
            SizeEstimate.exact(1),
            SizeEstimate.upperBound(250),
            FieldExportProfile.SENSITIVE_OR_MASKED,
            ScopeCategory.SCHEDULED_ON_BEHALF);
    ApprovalDecision decision =
        ApprovalDecision.required(
            List.of(ApprovalReason.SENSITIVE_FIELDS, ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD),
            new ApprovalBudget(100, 2000));

    ApprovalSummary summary = ApprovalSummaryProjector.project(facts, decision, LIMITS);

    assertThat(summary.estimateRows())
        .isEqualTo(new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.EXACT, 1L, 1));
    assertThat(summary.estimateBytes())
        .isEqualTo(new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UPPER_BOUND, 250L, 250));
    assertThat(summary.fieldProfile()).isEqualTo(FieldExportProfile.SENSITIVE_OR_MASKED);
    assertThat(summary.scopeCategory()).isEqualTo(ScopeCategory.SCHEDULED_ON_BEHALF);
    assertThat(summary.formatExecutable()).isTrue();
  }

  @Test
  void notRequiredKeepsNoneRequiredPlaceholderAndFormatCapability() {
    ApprovalFacts facts =
        facts(
            SizeEstimate.exact(3),
            SizeEstimate.exact(1024),
            FieldExportProfile.CLEAN,
            ScopeCategory.SELF_SINGLE_GAME);
    ApprovalDecision decision = ApprovalDecision.notRequired(new ApprovalBudget(500, 4096));

    ApprovalSummary summary = ApprovalSummaryProjector.project(facts, decision, LIMITS);

    assertThat(summary.reasons()).containsExactly(ApprovalReason.NONE_REQUIRED);
    assertThat(summary.formatExecutable()).isTrue();
    assertThat(summary.estimateRows().kind()).isEqualTo(ApprovalSummary.Kind.EXACT);
  }

  @Test
  void rejectDecisionCannotBeProjected() {
    ApprovalFacts facts =
        facts(
            SizeEstimate.unknown(),
            SizeEstimate.unknown(),
            FieldExportProfile.DENIED,
            ScopeCategory.SELF_SINGLE_GAME);
    ApprovalDecision reject = ApprovalDecision.reject(List.of(ApprovalReason.FIELD_EXPORT_DENIED));

    assertThatThrownBy(() -> ApprovalSummaryProjector.project(facts, reject, LIMITS))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("REJECT");
  }

  // ---- 编码：稳定顺序与精确字面量 ----

  @Test
  void encodeUsesStableSchemaV1OrderAndExactShape() {
    ApprovalSummary summary =
        new ApprovalSummary(
            new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 5000),
            new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 4000000),
            List.of(
                ApprovalReason.SENSITIVE_FIELDS,
                ApprovalReason.SIZE_UNKNOWN,
                ApprovalReason.SCOPE_REQUIRES_APPROVAL),
            FieldExportProfile.SENSITIVE_OR_MASKED,
            ScopeCategory.SELF_SINGLE_GAME,
            true);

    String encoded = ApprovalSummaryCodec.encode(summary);

    assertThat(encoded)
        .isEqualTo(
            "{\"schema\":\"approval-summary-v1\","
                + "\"estimate\":{"
                + "\"rows\":{\"kind\":\"UNKNOWN\",\"value\":null,\"displayUpper\":5000},"
                + "\"bytes\":{\"kind\":\"UNKNOWN\",\"value\":null,\"displayUpper\":4000000}},"
                + "\"reasons\":[\"SENSITIVE_FIELDS\",\"SIZE_UNKNOWN\",\"SCOPE_REQUIRES_APPROVAL\"],"
                + "\"fieldProfile\":\"SENSITIVE_OR_MASKED\","
                + "\"scopeCategory\":\"SELF_SINGLE_GAME\","
                + "\"formatExecutable\":true}");
    assertThat(ApprovalSummaryCodec.encode(summary)).isEqualTo(encoded);
  }

  // ---- 解码：正例 ----

  @Test
  void decodeRoundTripsEveryAxisCategoryAndFlagCombination() {
    for (ApprovalSummary.Kind kind : ApprovalSummary.Kind.values()) {
      Long value = kind == ApprovalSummary.Kind.UNKNOWN ? null : 7L;
      long upper = kind == ApprovalSummary.Kind.UNKNOWN ? 91 : 7;
      for (FieldExportProfile profile : FieldExportProfile.values()) {
        for (ScopeCategory scope : ScopeCategory.values()) {
          for (boolean executable : new boolean[] {true, false}) {
            ApprovalSummary summary =
                new ApprovalSummary(
                    new ApprovalSummary.EstimateSize(kind, value, upper),
                    new ApprovalSummary.EstimateSize(kind, value, upper),
                    List.of(ApprovalReason.NONE_REQUIRED),
                    profile,
                    scope,
                    executable);
            assertThat(ApprovalSummaryCodec.decode(ApprovalSummaryCodec.encode(summary)))
                .isEqualTo(summary);
          }
        }
      }
    }
  }

  // ---- 解码：反例（任一违例均拒绝，不伪造成功） ----

  @Test
  void decodeRejectsMalformedOrForeignDocuments() {
    String valid = ApprovalSummaryCodec.encode(sample());

    assertRejected(null);
    assertRejected("");
    assertRejected("   ");
    assertRejected("not-json");
    assertRejected("[1,2,3]");
    assertRejected(valid + "{}");
    // 重复键：严格重复检测生效，不静默取后值。
    assertRejected(
        valid.replace(
            "{\"schema\":\"approval-summary-v1\",",
            "{\"schema\":\"approval-summary-v1\",\"schema\":\"approval-summary-v1\","));
    // 未知 schema。
    assertRejected(valid.replace("approval-summary-v1", "approval-summary-v2"));
    // 额外字段（根 / estimate / 轴）。
    assertRejected(valid.replace("{\"schema\":", "{\"extra\":1,\"schema\":"));
    assertRejected(valid.replace("\"estimate\":{", "\"estimate\":{\"note\":\"x\","));
    assertRejected(valid.replace("\"rows\":{", "\"rows\":{\"note\":\"x\","));
    // 缺字段（根 / 轴）。
    assertRejected(valid.replace("\"formatExecutable\":true", "\"formatExecutableX\":true"));
    assertRejected(valid.replace(",\"displayUpper\":5000", ""));
    // 未知枚举（原因 / fieldProfile / scopeCategory / kind），大小写不宽容。
    assertRejected(valid.replace("THRESHOLD_UNCONFIGURED", "SOMETHING_NEW"));
    assertRejected(valid.replace("CLEAN", "SPOTLESS"));
    assertRejected(valid.replace("SELF_SINGLE_GAME", "SELF_MULTI_GAME"));
    assertRejected(valid.replace("\"kind\":\"UNKNOWN\"", "\"kind\":\"ESTIMATED\""));
    assertRejected(valid.replace("\"kind\":\"UNKNOWN\"", "\"kind\":\"unknown\""));
    // 类型错配。
    assertRejected(valid.replace("\"value\":null", "\"value\":0"));
    assertRejected(valid.replace("\"displayUpper\":5000", "\"displayUpper\":\"5000\""));
    assertRejected(valid.replace("\"displayUpper\":5000", "\"displayUpper\":5000.5"));
    assertRejected(valid.replace("\"formatExecutable\":true", "\"formatExecutable\":\"true\""));
    assertRejected(valid.replace("\"reasons\":[", "\"reasons\":[1,"));
    // 数值违例：负值、Known 的 displayUpper 与 value 不等。
    assertRejected(valid.replace("\"displayUpper\":5000", "\"displayUpper\":-1"));
    String exact = ApprovalSummaryCodec.encode(exactSummary());
    assertRejected(
        exact.replace(
            "{\"kind\":\"EXACT\",\"value\":1,\"displayUpper\":1}",
            "{\"kind\":\"EXACT\",\"value\":1,\"displayUpper\":2}"));
    // 空原因数组。
    assertRejected(valid.replace("\"reasons\":[\"THRESHOLD_UNCONFIGURED\"]", "\"reasons\":[]"));
    // 超长（超过列上限）。
    assertRejected("{\"schema\":\"" + "a".repeat(ApprovalSummaryCodec.MAX_LENGTH) + "\"}");
  }

  @Test
  void decodeRejectsDuplicateReasons() {
    String duplicated =
        "{\"schema\":\"approval-summary-v1\",\"estimate\":{"
            + "\"rows\":{\"kind\":\"UNKNOWN\",\"value\":null,\"displayUpper\":500},"
            + "\"bytes\":{\"kind\":\"UNKNOWN\",\"value\":null,\"displayUpper\":4096}},"
            + "\"reasons\":[\"SIZE_UNKNOWN\",\"SIZE_UNKNOWN\"],"
            + "\"fieldProfile\":\"CLEAN\",\"scopeCategory\":\"SELF_SINGLE_GAME\","
            + "\"formatExecutable\":true}";

    assertThatThrownBy(() -> ApprovalSummaryCodec.decode(duplicated))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("重复");
  }

  @Test
  void decodeRejectsIntegersOutsideLosslessLongRange() {
    // V01 反例：2^64 在旧实现中被 longValue() 截断为 0，恰好与 displayUpper=0 满足 Known 等值规则。
    // 断言具体性质：拒绝必须发生在该槽位的 64 位范围检查，而不是“解码成 0 后成功”或别的校验。
    assertRangeRejected(rowAxis(knownAxis("EXACT", "18446744073709551616", "0")), "rows.value");
    // Long.MAX_VALUE + 1：正向溢出，不得截断成负数或回绕。
    assertRangeRejected(rowAxis(knownAxis("EXACT", "9223372036854775808", "0")), "rows.value");
    // Long.MIN_VALUE - 1：负向溢出，不得回绕成合法正数。
    assertRangeRejected(rowAxis(knownAxis("EXACT", "-9223372036854775809", "0")), "rows.value");
    // displayUpper 自身溢出：UNKNOWN 轴（value 为 null）不得因跳过 value 而归零放行。
    assertRangeRejected(rowAxis(unknownAxis("18446744073709551616")), "rows.displayUpper");
    // Known 轴的 displayUpper 溢出同样拒绝，不被同轴合法 value 掩盖（旧实现会回绕为负数再报非负）。
    assertRangeRejected(
        rowAxis(knownAxis("UPPER_BOUND", "1", "9223372036854775808")), "rows.displayUpper");
    // bytes 轴走同一解析路径，不得只在 rows 轴生效：value 与 displayUpper 两个槽位各一条。
    assertRangeRejected(
        summaryJson(unknownAxis("1"), knownAxis("EXACT", "18446744073709551616", "0")),
        "bytes.value");
    assertRangeRejected(
        summaryJson(unknownAxis("1"), unknownAxis("9223372036854775808")),
        "bytes.displayUpper");
  }

  @Test
  void decodeAcceptsLosslessLongMaxBoundaryAndKeepsNonNegativeInvariant() {
    // 合法上界：Long.MAX_VALUE 在 long 范围内且满足 Known 等值规则，必须无损解码而不是被拒绝。
    String maxKnown =
        summaryJson(
            knownAxis("EXACT", "9223372036854775807", "9223372036854775807"), unknownAxis("1"));

    assertThat(ApprovalSummaryCodec.decode(maxKnown).estimateRows())
        .isEqualTo(
            new ApprovalSummary.EstimateSize(
                ApprovalSummary.Kind.EXACT, Long.MAX_VALUE, Long.MAX_VALUE));

    // 编码侧同样不得截断：两个槽位都取 Long.MAX_VALUE 时 encode→decode 稳定等值。
    ApprovalSummary maxSummary =
        new ApprovalSummary(
            new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, Long.MAX_VALUE),
            new ApprovalSummary.EstimateSize(
                ApprovalSummary.Kind.EXACT, Long.MAX_VALUE, Long.MAX_VALUE),
            List.of(ApprovalReason.NONE_REQUIRED),
            FieldExportProfile.CLEAN,
            ScopeCategory.SELF_SINGLE_GAME,
            true);
    assertThat(ApprovalSummaryCodec.decode(ApprovalSummaryCodec.encode(maxSummary)))
        .isEqualTo(maxSummary);

    // 范围内但为负（Long.MIN_VALUE）：范围检查放行后仍由既有非负不变量拒绝，证明检查未放宽。
    assertThatThrownBy(
            () ->
                ApprovalSummaryCodec.decode(
                    summaryJson(
                        knownAxis("EXACT", "-9223372036854775808", "0"), unknownAxis("1"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("非负");
  }

  @Test
  void estimateRejectsIllegalValueShapesAtConstruction() {
    assertThatThrownBy(() -> new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, 1L, 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("UNKNOWN");
    assertThatThrownBy(() -> new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.EXACT, null, 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Known");
    assertThatThrownBy(() -> new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.EXACT, -1L, -1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.EXACT, 5L, 6))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("displayUpper");
    assertThatThrownBy(
            () ->
                new ApprovalSummary(
                    new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 1),
                    new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 1),
                    List.of(),
                    FieldExportProfile.CLEAN,
                    ScopeCategory.SELF_SINGLE_GAME,
                    true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("原因");
  }

  // ---- 摘要不是指纹输入（反射级证明，不依赖旧测试绿灯） ----

  @Test
  void summaryIsAbsentFromFingerprintSnapshotAndCalculator() {
    Set<String> components =
        Arrays.stream(ApprovalFactSnapshot.class.getRecordComponents())
            .map(java.lang.reflect.RecordComponent::getName)
            .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));

    // F-1..F-11 的既有 12 个组件；新增摘要字段会在此显式改变指纹输入模型。
    assertThat(components)
        .containsExactly(
            "tenantId",
            "owner",
            "scheduleId",
            "questionId",
            "questionVersion",
            "datasetId",
            "query",
            "policyStamp",
            "format",
            "budget",
            "requestKey",
            "rulesVersion");
    // 指纹入口只接受快照单一参数：摘要没有进入计算器的路径。
    assertThat(ApprovalFingerprintCalculator.class.getDeclaredMethods())
        .filteredOn(method -> method.getName().equals("fingerprint"))
        .isNotEmpty()
        .allSatisfy(
            method ->
                assertThat(method.getParameterTypes()).containsExactly(ApprovalFactSnapshot.class));
  }

  // ---- 夹具 ----

  private static ApprovalSummary sample() {
    return new ApprovalSummary(
        new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 5000),
        new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 4000000),
        List.of(ApprovalReason.THRESHOLD_UNCONFIGURED),
        FieldExportProfile.CLEAN,
        ScopeCategory.SELF_SINGLE_GAME,
        true);
  }

  /** Known 轴文档：用于断言 displayUpper 与 value 必须相等（UNKNOWN 夹具不含该形态）。 */
  private static ApprovalSummary exactSummary() {
    return new ApprovalSummary(
        new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.EXACT, 1L, 1),
        new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UPPER_BOUND, 250L, 250),
        List.of(ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD),
        FieldExportProfile.CLEAN,
        ScopeCategory.SELF_SINGLE_GAME,
        true);
  }

  private static ApprovalFacts facts(
      SizeEstimate rows,
      SizeEstimate bytes,
      FieldExportProfile profile,
      ScopeCategory scope) {
    return new ApprovalFacts(
        ExportFormat.CSV,
        true,
        profile,
        false,
        false,
        scope,
        rows,
        bytes,
        0,
        0,
        LIMITS.rows(),
        LIMITS.bytes(),
        new ApprovalRuleConfig(null, null, null, null, "policy-test-v1", Set.of()));
  }

  private static void assertRejected(String json) {
    assertThatThrownBy(() -> ApprovalSummaryCodec.decode(json))
        .as("decode must reject: %s", json)
        .isInstanceOf(IllegalArgumentException.class);
  }

  /** 断言拒绝原因落在指定槽位的无损 long 范围检查，而非截断后另行失败。 */
  private static void assertRangeRejected(String json, String slot) {
    assertThatThrownBy(() -> ApprovalSummaryCodec.decode(json))
        .as("decode must reject out-of-long-range value at %s", slot)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(slot)
        .hasMessageContaining("64 位范围");
  }

  /** 完整 v1 文档夹具：rows 用给定轴，bytes 用 UNKNOWN 小上界，其余字段固定合法。 */
  private static String summaryJson(String rowsAxis, String bytesAxis) {
    return "{\"schema\":\"approval-summary-v1\",\"estimate\":{"
        + "\"rows\":" + rowsAxis + ","
        + "\"bytes\":" + bytesAxis + "},"
        + "\"reasons\":[\"NONE_REQUIRED\"],"
        + "\"fieldProfile\":\"CLEAN\",\"scopeCategory\":\"SELF_SINGLE_GAME\","
        + "\"formatExecutable\":true}";
  }

  /** 仅替换 rows 轴的完整文档（bytes 保持合法 UNKNOWN），用于隔离单轴数值反例。 */
  private static String rowAxis(String rowsAxis) {
    return summaryJson(rowsAxis, unknownAxis("1"));
  }

  private static String knownAxis(String kind, String value, String displayUpper) {
    return "{\"kind\":\"" + kind + "\",\"value\":" + value + ",\"displayUpper\":" + displayUpper + "}";
  }

  private static String unknownAxis(String displayUpper) {
    return "{\"kind\":\"UNKNOWN\",\"value\":null,\"displayUpper\":" + displayUpper + "}";
  }
}
