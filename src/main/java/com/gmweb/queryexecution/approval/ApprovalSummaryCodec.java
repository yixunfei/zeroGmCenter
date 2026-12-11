package com.gmweb.queryexecution.approval;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/**
 * 审批摘要严格编解码器（R3 §3.3；H20-EXPORT-APPROVAL-HTTP-SUMMARY / R1）。
 *
 * <p>单一职责：在 {@link ApprovalSummary} 与严格 {@code approval-summary-v1} JSON 之间
 * 双向转换。默认 ObjectMapper 的宽松行为不足以充当契约（未知字段静默丢弃、重复键覆盖、
 * 数字浮点化），故本类自带最小 {@link ObjectMapper} 并逐字段显式校验：
 *
 * <ul>
 *   <li><b>schema</b> 必须精确等于 {@code approval-summary-v1}；未知 schema 拒绝。</li>
 *   <li><b>字段集合精确</b>：顶层 6 键、每轴 3 键；额外字段、缺失字段、null 容器一律拒绝。</li>
 *   <li><b>枚举严格</b>：kind/reasons/fieldProfile/scopeCategory 只接受枚举名，大小写敏感。</li>
 *   <li><b>数值严格</b>：value/displayUpper 只接受整数节点且非负；UNKNOWN 的 value 必须为 null；
 *       Known 的 displayUpper 必须等于 value；浮点/字符串一律拒绝；整数必须可无损表示为
 *       {@code long}，超出 {@code Long.MIN_VALUE..Long.MAX_VALUE} 的 JSON 整数一律拒绝
 *       （不截断、不取模、不饱和）。</li>
 *   <li><b>有界</b>：编码结果超过 4000 字符（列上限）即拒绝；输入超长不进入解析。</li>
 *   <li><b>完整消费</b>：解析后必须无尾随内容；重复键按解析器的严格重复检测拒绝。</li>
 * </ul>
 *
 * <p>不含任何指纹、过滤值、字段值、question 文本、连接串或凭据槽位：本 schema 无处存放，
 * 解码也不存在忽略未知键的路径。编码顺序固定（不依赖 Map 迭代顺序），同一摘要字节稳定。
 *
 * <p>无状态、无 IO、无 Spring 依赖；不查配置、不重算估计、不参与授权/CAS/审计。
 */
public final class ApprovalSummaryCodec {

  /** 摘要 schema 字面量；解码要求精确相等。 */
  public static final String SCHEMA = "approval-summary-v1";

  /** 与 V52 列 {@code approval_summary_json VARCHAR(4000)} 一致的最大字符数。 */
  public static final int MAX_LENGTH = 4000;

  private static final String SCHEMA_KEY = "schema";
  private static final String ESTIMATE_KEY = "estimate";
  private static final String ROWS_KEY = "rows";
  private static final String BYTES_KEY = "bytes";
  private static final String KIND_KEY = "kind";
  private static final String VALUE_KEY = "value";
  private static final String DISPLAY_UPPER_KEY = "displayUpper";
  private static final String REASONS_KEY = "reasons";
  private static final String FIELD_PROFILE_KEY = "fieldProfile";
  private static final String SCOPE_CATEGORY_KEY = "scopeCategory";
  private static final String FORMAT_EXECUTABLE_KEY = "formatExecutable";

  private static final List<String> ROOT_KEYS =
      List.of(
          SCHEMA_KEY,
          ESTIMATE_KEY,
          REASONS_KEY,
          FIELD_PROFILE_KEY,
          SCOPE_CATEGORY_KEY,
          FORMAT_EXECUTABLE_KEY);
  private static final List<String> ESTIMATE_KEYS = List.of(ROWS_KEY, BYTES_KEY);
  private static final List<String> AXIS_KEYS =
      List.of(KIND_KEY, VALUE_KEY, DISPLAY_UPPER_KEY);

  /**
   * 严格解析器：开启重复键检测；不解码浮点为小数（数值轴只接受整数节点，见 {@link #axis}）。
   */
  private static final ObjectMapper MAPPER =
      new ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());

  private ApprovalSummaryCodec() {}

  /**
   * 序列化为固定顺序的严格 JSON；超过列上限即拒绝，不截断、不省略字段。
   *
   * @param summary 不可变摘要投影
   * @return 稳定字节的 schema v1 JSON
   */
  public static String encode(ApprovalSummary summary) {
    Objects.requireNonNull(summary, "summary 缺失：摘要编码必需输入");
    ObjectNode root = MAPPER.createObjectNode();
    root.put(SCHEMA_KEY, SCHEMA);
    ObjectNode estimate = root.putObject(ESTIMATE_KEY);
    estimate.set(ROWS_KEY, axis(summary.estimateRows()));
    estimate.set(BYTES_KEY, axis(summary.estimateBytes()));
    ArrayNode reasons = root.putArray(REASONS_KEY);
    for (ApprovalReason reason : summary.reasons()) reasons.add(reason.name());
    root.put(FIELD_PROFILE_KEY, summary.fieldProfile().name());
    root.put(SCOPE_CATEGORY_KEY, summary.scopeCategory().name());
    root.put(FORMAT_EXECUTABLE_KEY, summary.formatExecutable());
    String encoded;
    try {
      encoded = MAPPER.writeValueAsString(root);
    } catch (IOException failure) {
      throw new IllegalArgumentException("审批摘要编码失败", failure);
    }
    if (encoded.length() > MAX_LENGTH)
      throw new IllegalArgumentException("审批摘要超长：超过列上限 " + MAX_LENGTH + " 字符");
    return encoded;
  }

  private static ObjectNode axis(ApprovalSummary.EstimateSize estimate) {
    ObjectNode node = MAPPER.createObjectNode();
    node.put(KIND_KEY, estimate.kind().name());
    if (estimate.value() == null) node.putNull(VALUE_KEY);
    else node.put(VALUE_KEY, estimate.value().longValue());
    node.put(DISPLAY_UPPER_KEY, estimate.displayUpper());
    return node;
  }

  /**
   * 严格解析 schema v1 摘要。
   *
   * @param json 待解析 JSON；null/空白/超长/非法结构一律拒绝
   * @return 不可变摘要投影
   * @throws IllegalArgumentException 任何契约违例（schema/字段集合/枚举/数值/超长/尾随内容）
   */
  public static ApprovalSummary decode(String json) {
    if (json == null || json.isBlank()) throw new IllegalArgumentException("审批摘要缺失或空白");
    if (json.length() > MAX_LENGTH)
      throw new IllegalArgumentException("审批摘要超长：超过列上限 " + MAX_LENGTH + " 字符");
    JsonNode root = parse(json);
    requireObject(root, "摘要根");
    requireExactKeys(root, ROOT_KEYS, "摘要根");
    // schema 精确匹配：未知/未来版本一律拒绝（读取侧降级属后续查询切片）。
    if (!SCHEMA.equals(requireText(root.get(SCHEMA_KEY), SCHEMA_KEY)))
      throw new IllegalArgumentException(SCHEMA_KEY + " 不是受支持的摘要 schema");

    JsonNode estimate = root.get(ESTIMATE_KEY);
    requireObject(estimate, "estimate");
    requireExactKeys(estimate, ESTIMATE_KEYS, "estimate");

    JsonNode reasonsNode = root.get(REASONS_KEY);
    if (!reasonsNode.isArray()) throw new IllegalArgumentException("reasons 必须为数组");
    if (reasonsNode.isEmpty()) throw new IllegalArgumentException("reasons 至少一项");
    List<ApprovalReason> reasons = new ArrayList<>(reasonsNode.size());
    for (JsonNode item : reasonsNode) {
      reasons.add(enumValue(ApprovalReason.class, item, "reasons"));
    }

    return new ApprovalSummary(
        axis(estimate.get(ROWS_KEY), "estimate.rows"),
        axis(estimate.get(BYTES_KEY), "estimate.bytes"),
        reasons,
        enumValue(FieldExportProfile.class, root.get(FIELD_PROFILE_KEY), FIELD_PROFILE_KEY),
        enumValue(ScopeCategory.class, root.get(SCOPE_CATEGORY_KEY), SCOPE_CATEGORY_KEY),
        boolValue(root.get(FORMAT_EXECUTABLE_KEY)));
  }

  private static JsonNode parse(String json) {
    try (JsonParser parser = MAPPER.createParser(json)) {
      JsonNode node = MAPPER.readTree(parser);
      if (node == null || node.isMissingNode())
        throw new IllegalArgumentException("审批摘要不是合法 JSON 值");
      if (parser.nextToken() != null)
        throw new IllegalArgumentException("审批摘要含尾随内容");
      return node;
    } catch (IOException failure) {
      throw new IllegalArgumentException("审批摘要不是合法 JSON", failure);
    }
  }

  /**
   * 单轴严格解析：UNKNOWN 要求 {@code value} 为 JSON null；Known 要求整数。
   * 非负与 {@code displayUpper == value} 由 {@link ApprovalSummary.EstimateSize} 构造器强制。
   */
  private static ApprovalSummary.EstimateSize axis(JsonNode node, String name) {
    requireObject(node, name);
    requireExactKeys(node, AXIS_KEYS, name);
    ApprovalSummary.Kind kind = enumValue(ApprovalSummary.Kind.class, node.get(KIND_KEY), name + ".kind");
    long displayUpper = integral(node.get(DISPLAY_UPPER_KEY), name + ".displayUpper");
    JsonNode valueNode = node.get(VALUE_KEY);
    if (kind == ApprovalSummary.Kind.UNKNOWN) {
      if (!valueNode.isNull())
        throw new IllegalArgumentException(name + ".value 对 UNKNOWN 必须为 null");
      return new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, displayUpper);
    }
    if (!valueNode.isIntegralNumber())
      throw new IllegalArgumentException(name + ".value 对 Known 必须为整数");
    // Known value 与 displayUpper 共用同一无损范围检查，不存在绕过路径。
    long value = integral(valueNode, name + ".value");
    return new ApprovalSummary.EstimateSize(kind, value, displayUpper);
  }

  private static void requireObject(JsonNode node, String name) {
    if (node == null || !node.isObject()) throw new IllegalArgumentException(name + " 必须为 JSON 对象");
  }

  private static void requireExactKeys(JsonNode node, List<String> expected, String name) {
    List<String> actual = new ArrayList<>();
    for (Iterator<String> names = node.fieldNames(); names.hasNext(); ) actual.add(names.next());
    for (String key : actual) {
      if (!expected.contains(key))
        throw new IllegalArgumentException(name + " 含未知字段：" + key);
    }
    for (String key : expected) {
      if (!node.has(key)) throw new IllegalArgumentException(name + " 缺字段：" + key);
    }
    if (actual.size() != expected.size())
      throw new IllegalArgumentException(name + " 字段集合与 schema 不一致");
  }

  private static String requireText(JsonNode node, String name) {
    if (node == null || !node.isTextual()) throw new IllegalArgumentException(name + " 必须为字符串");
    return node.textValue();
  }

  private static boolean boolValue(JsonNode node) {
    if (node == null || !node.isBoolean())
      throw new IllegalArgumentException(FORMAT_EXECUTABLE_KEY + " 必须为布尔值");
    return node.booleanValue();
  }

  private static long integral(JsonNode node, String name) {
    if (node == null || !node.isIntegralNumber())
      throw new IllegalArgumentException(name + " 必须为整数");
    // 无损边界（H20-HTTP-SUMMARY-PERSISTENCE-01）：Jackson 对超出 long 的 JSON 整数使用
    // BigIntegerNode，直接 longValue() 会静默截断（2^64 → 0），使溢出值伪装成合法零值。
    // canConvertToLong() 在 BigIntegerNode 上是与 Long.MIN_VALUE/Long.MAX_VALUE 的双端比较
    // （Jackson 2.17.2 字节码核实），在 LongNode/IntNode 上恒为 true；因此这是 long 范围的
    // 精确判定。超范围值在此拒绝，不做取模、饱和或归零。
    if (!node.canConvertToLong()) throw new IllegalArgumentException(name + " 超出 64 位范围");
    return node.longValue();
  }

  private static <E extends Enum<E>> E enumValue(Class<E> type, JsonNode node, String name) {
    String text = requireText(node, name);
    for (E candidate : type.getEnumConstants()) {
      if (candidate.name().equals(text)) return candidate;
    }
    throw new IllegalArgumentException(name + " 含未知枚举值");
  }
}
