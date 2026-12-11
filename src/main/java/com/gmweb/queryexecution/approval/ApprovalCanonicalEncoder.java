package com.gmweb.queryexecution.approval;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 审批指纹规范编码器（R5 §3.2/§3.6）。无状态纯函数：事实快照 → 规范字节
 * → SHA-256 小写 64 位 hex（哈希在 {@link ApprovalFingerprintCalculator}）。
 *
 * <p><b>字节语法</b>（版本化域前缀，与缓存键/旧链 canonicalRequest 指纹隔离）：
 *
 * <pre>
 * encoding   := prefix topRecord
 * prefix     := 's' len ':' DOMAIN-bytes          // len 为 UTF-8 字节数（十进制）
 * topRecord  := 'm' fieldCount ':' fields...
 * field      := 'f' nameLen ':' nameBytes value   // 字段名带字节长度
 * value      := tag payload                       // 单字节类型标签先于内容
 * string     := 's' utf8Len ':' bytes             // 长度为 UTF-8 字节数
 * int        := 'i' len ':' digits                // Long.toString 规范十进制，无多余零
 * decimal    := 'd' len ':' canonicalPlain        // 规范化十进制平凡串（见下）
 * bool       := 'b' len ':' ("true"|"false")      // R5 布尔小写文本
 * instant    := 't' len ':' epochMilliDigits      // 等价时刻稳定
 * null       := 'n'                               // R5 显式特例：无长度无载荷，
 *                                                 // 与空串 's0:'、空容器 'l0:'/'m0:' 字节不同
 * map        := 'm' size ':' (key value)...
 * list       := 'l' size ':' value...             // 保序
 * multiset   := 'x' size ':' value...             // 元素按完整编码字节排序，重复保留
 * </pre>
 *
 * <p>长度契约：除 null 特例外，每个标量值（含整数、小数、布尔、时间的
 * 载荷）均带 ASCII 十进制字节长度前缀；字段名带字节长度；容器同时带元素
 * 计数并递归编码（计数 + 递归结构并存，不能靠分隔符拼接消歧）。
 *
 * <p>小数规范化（R5 §3.6）：按数值规范化十进制值——去除无意义标度，所有
 * 零（0、0.0、0.00、-0.0；BigDecimal 无负零符号）统一为 'd1:0'；数值等价的
 * 1.0 与 1.00 同为 'd1:1'。小数保留 'd' 类型标签：小数 1 与整数 1（'i'）、
 * 字符串 "1"（'s'）字节不同。不做 double 转换、不对未知 Number/任意对象
 * 调 toString 生成身份。
 *
 * <p>map 排序规则：条目按 key 的完整规范字节（即 {@code 's' len ':' bytes}）
 * 做<b>无符号逐字节字典序</b>比较，平台无关。长度十进制文本参与逐字节比较，
 * 因此排序不是"较短 key 排在前"：例如 10 字节名 key（编码 's' '1' '0' ':' ...）
 * 与 1 字节名 key（'s' '1' ':' ...）比较到第三字节 '0'(0x30) &lt; ':'(0x3A)，
 * 前者排在前。多重集元素按各自完整编码字节做同样的无符号字典序比较。
 *
 * <p>类型区分：整数 1（'i'）、小数 1（'d'）与字符串 "1"（'s'）字节不同；
 * null（'n'）与空串（'s0:'）不同。不 trim、不折叠大小写、不做 Unicode 归一化。
 *
 * <p>安全：本类不落日志；异常消息仅含类别，不含原始值（R5 §3.5）。
 */
public final class ApprovalCanonicalEncoder {

  /** 无状态；包内可实例化（由 {@link ApprovalFingerprintCalculator} 组合）。 */
  ApprovalCanonicalEncoder() {}

  // ---- 类型标签（单字节，先于内容，非分隔符消歧） ----
  static final byte TAG_STRING = 's';
  static final byte TAG_INT = 'i';
  static final byte TAG_DECIMAL = 'd';
  static final byte TAG_BOOL = 'b';
  static final byte TAG_INSTANT = 't';
  static final byte TAG_NULL = 'n';
  static final byte TAG_MAP = 'm';
  static final byte TAG_LIST = 'l';
  static final byte TAG_MULTISET = 'x';

  /** 顶层字段数：F1.tenantId,F2.owner,F2.scheduleId,F3.questionId,F3.questionVersion,F4.datasetId,F5.query,F6.policyStamp,F7.format,F8.budgetRows,F8.budgetBytes,F9.formatExecutable,F10.requestKey,F11.rulesVersion。 */
  private static final int TOP_FIELD_COUNT = 14;

  /**
   * 编码完整事实快照为规范字节（供 {@link ApprovalFingerprintCalculator} 与
   * 测试核对；不得写日志）。字段固定按上列顺序，不依赖调用方顺序。
   */
  public byte[] encode(ApprovalFactSnapshot snapshot) {
    java.util.Objects.requireNonNull(snapshot, "snapshot");
    ByteSink sink = new ByteSink();
    encodeString(sink, ApprovalFactSnapshot.DOMAIN);
    sink.beginRecord(TOP_FIELD_COUNT);
    sink.field("F1.tenantId");
    encodeInt(sink, snapshot.tenantId());
    sink.field("F2.owner");
    encodeString(sink, snapshot.owner());
    sink.field("F2.scheduleId");
    if (snapshot.scheduleId() == null) encodeNull(sink);
    else encodeInt(sink, snapshot.scheduleId());
    sink.field("F3.questionId");
    encodeInt(sink, snapshot.questionId());
    sink.field("F3.questionVersion");
    encodeInt(sink, snapshot.questionVersion());
    sink.field("F4.datasetId");
    encodeInt(sink, snapshot.datasetId());
    encodeQuery(sink, snapshot.query());
    sink.field("F6.policyStamp");
    encodeString(sink, snapshot.policyStamp());
    sink.field("F7.format");
    encodeString(sink, snapshot.format().name());
    sink.field("F8.budgetRows");
    encodeInt(sink, snapshot.budget().rows());
    sink.field("F8.budgetBytes");
    encodeInt(sink, snapshot.budget().bytes());
    sink.field("F9.formatExecutable");
    encodeBool(sink, snapshot.formatExecutable());
    sink.field("F10.requestKey");
    encodeString(sink, snapshot.requestKey());
    sink.field("F11.rulesVersion");
    encodeString(sink, snapshot.rulesVersion());
    return sink.toBytes();
  }

  // ---- F-5：查询定义 + 执行戳（嵌套结构） ----
  private void encodeQuery(ByteSink sink, ApprovalFactSnapshot.CanonicalQuery query) {
    sink.field("F5.query");
    sink.beginRecord(query.filterGroup() == null ? 11 : 12);
    encodeContext(sink, query.context());
    sink.field("F5.fields");
    sink.beginList(query.fields().size());
    for (String field : query.fields()) encodeString(sink, field);
    sink.field("F5.filters");
    sink.beginList(query.filters().size());
    for (var filter : query.filters()) encodeFilter(sink, filter);
    sink.field("F5.sort");
    sink.beginList(query.sort().size());
    for (var sort : query.sort()) {
      sink.beginRecord(2); // field, descending
      sink.field("field");
      encodeString(sink, sort.field());
      sink.field("descending");
      encodeBool(sink, sort.descending());
    }
    sink.field("F5.aggregation");
    if (query.aggregation() == null) encodeNull(sink);
    else encodeAggregation(sink, query.aggregation());
    sink.field("F5.limit");
    encodeInt(sink, query.limit());
    sink.field("F5.stamp.datasetId");
    encodeInt(sink, query.datasetId());
    sink.field("F5.stamp.routeId");
    encodeInt(sink, query.routeId());
    sink.field("F5.stamp.bindingId");
    encodeInt(sink, query.bindingId());
    sink.field("F5.stamp.connectionId");
    encodeInt(sink, query.connectionId());
    encodeVersions(sink, query.versions());
    if (query.filterGroup() != null) {
      sink.field("F5.filterGroup");
      encodeFilterGroup(sink, query.filterGroup());
    }
  }

  private void encodeFilterGroup(ByteSink sink, ApprovalFactSnapshot.CanonicalFilterGroup group) {
    sink.beginRecord(group.nestedScopeField() == null ? 3 : 4);
    sink.field("logic");
    encodeString(sink, group.logic().name());
    sink.field("filters");
    sink.beginList(group.filters().size());
    for (var filter : group.filters()) encodeFilter(sink, filter);
    sink.field("groups");
    sink.beginList(group.groups().size());
    for (var child : group.groups()) encodeFilterGroup(sink, child);
    if (group.nestedScopeField() != null) {
      sink.field("nestedScopeField");
      encodeString(sink, group.nestedScopeField());
    }
  }

  private void encodeFilter(ByteSink sink, ApprovalFactSnapshot.CanonicalFilter filter) {
    sink.beginRecord(filter.relativeTime() == null ? 4 : 5);
    sink.field("field");
    encodeString(sink, filter.field());
    sink.field("operator");
    encodeString(sink, filter.operator());
    sink.field("value");
    if (filter.value() == null) encodeNull(sink);
    else encodeValue(sink, filter.value());
    sink.field("candidates");
    if (filter.candidates() == null) encodeNull(sink);
    else {
      sink.beginList(filter.candidates().size());
      for (var candidate : filter.candidates()) encodeValue(sink, candidate);
    }
    if (filter.relativeTime() != null) {
      var window = filter.relativeTime();
      sink.field("relativeTime");
      sink.beginRecord(6);
      sink.field("mode");
      encodeString(sink, window.definition().mode().name());
      sink.field("unit");
      encodeString(sink, window.definition().unit().name());
      sink.field("amount");
      encodeInt(sink, window.definition().amount());
      sink.field("timeZone");
      encodeString(sink, window.definition().timeZone());
      sink.field("startInclusive");
      encodeValue(sink, new CanonicalValue.OfInstant(window.bounds().startInclusive()));
      sink.field("endExclusive");
      encodeValue(sink, new CanonicalValue.OfInstant(window.bounds().endExclusive()));
    }
  }

  private void encodeAggregation(ByteSink sink, ApprovalFactSnapshot.CanonicalAggregation aggregation) {
    sink.beginRecord(aggregation.timeBuckets().isEmpty() ? 2 : 3);
    sink.field("groups");
    sink.beginList(aggregation.groups().size());
    for (String group : aggregation.groups()) encodeString(sink, group);
    sink.field("metrics");
    sink.beginList(aggregation.metrics().size());
    for (var metric : aggregation.metrics()) {
      sink.beginRecord(2); // operation, field
      sink.field("operation");
      encodeString(sink, metric.operation());
      sink.field("field");
      if (metric.field() == null) encodeNull(sink);
      else encodeString(sink, metric.field());
    }
    if (!aggregation.timeBuckets().isEmpty()) {
      sink.field("timeBuckets");
      var entries = new ArrayList<>(aggregation.timeBuckets().entrySet());
      entries.sort((left, right) -> compareKeyBytes(left.getKey(), right.getKey()));
      sink.beginMap(entries.size());
      for (var entry : entries) {
        encodeString(sink, entry.getKey());
        sink.beginRecord(2);
        sink.field("unit");
        encodeString(sink, entry.getValue().unit().name());
        sink.field("timeZone");
        encodeString(sink, entry.getValue().timeZone());
      }
    }
  }

  // ---- map：条目按 key 规范字节字典序（无符号字节序，平台无关） ----
  private void encodeContext(ByteSink sink, Map<String, CanonicalValue> context) {
    sink.field("context");
    List<Map.Entry<String, CanonicalValue>> entries = new ArrayList<>(context.entrySet());
    entries.sort((a, b) -> compareKeyBytes(a.getKey(), b.getKey()));
    sink.beginMap(entries.size());
    for (var entry : entries) {
      encodeString(sink, entry.getKey());
      encodeValue(sink, entry.getValue());
    }
  }

  private void encodeVersions(ByteSink sink, Map<String, Long> versions) {
    sink.field("F5.stamp.versions");
    List<Map.Entry<String, Long>> entries = new ArrayList<>(versions.entrySet());
    entries.sort((a, b) -> compareKeyBytes(a.getKey(), b.getKey()));
    sink.beginMap(entries.size());
    for (var entry : entries) {
      encodeString(sink, entry.getKey());
      encodeInt(sink, entry.getValue());
    }
  }

  /** key 规范字节字典序：完整前缀 's' len ':' bytes 的无符号逐字节比较。 */
  static int compareKeyBytes(String left, String right) {
    return Arrays.compareUnsigned(canonicalKeyBytes(left), canonicalKeyBytes(right));
  }

  private static byte[] canonicalKeyBytes(String key) {
    ByteSink sink = new ByteSink();
    encodeString(sink, key);
    return sink.toBytes();
  }

  // ---- CanonicalValue 派发（精确运行时类型；未知类型不可能——sealed 值域） ----
  void encodeValue(ByteSink sink, CanonicalValue value) {
    if (value instanceof CanonicalValue.OfInt intValue) encodeInt(sink, intValue.value());
    else if (value instanceof CanonicalValue.OfDecimal decimal) encodeDecimal(sink, decimal.value());
    else if (value instanceof CanonicalValue.OfBool bool) encodeBool(sink, bool.value());
    else if (value instanceof CanonicalValue.OfInstant instant) encodeInstant(sink, instant.value());
    else if (value instanceof CanonicalValue.OfString str) encodeString(sink, str.value());
    else if (value instanceof CanonicalValue.OfNull) encodeNull(sink);
    else if (value instanceof CanonicalValue.OfMultiset multiset) encodeMultiset(sink, multiset);
    else throw new IllegalArgumentException("未知的规范值类型，拒绝编码");
  }

  private void encodeMultiset(ByteSink sink, CanonicalValue.OfMultiset multiset) {
    // 每个元素先编码为完整规范字节，再按字节序排序后输出（重复保留）
    List<byte[]> encoded = new ArrayList<>(multiset.elements().size());
    ByteSink[] parts = new ByteSink[multiset.elements().size()];
    for (int i = 0; i < multiset.elements().size(); i++) {
      parts[i] = new ByteSink();
      encodeValue(parts[i], multiset.elements().get(i));
      encoded.add(parts[i].toBytes());
    }
    encoded.sort(Arrays::compareUnsigned);
    sink.tag(TAG_MULTISET);
    sink.length(encoded.size());
    for (byte[] element : encoded) sink.raw(element);
  }

  // ---- 标量编码（除 null 特例外均带载荷字节长度前缀） ----
  static void encodeString(ByteSink sink, String value) {
    byte[] bytes = strictUtf8(value);
    sink.tag(TAG_STRING);
    sink.length(bytes.length);
    sink.raw(bytes);
  }

  static void encodeInt(ByteSink sink, long value) {
    byte[] payload = Long.toString(value).getBytes(StandardCharsets.US_ASCII);
    sink.tag(TAG_INT);
    sink.length(payload.length);
    sink.raw(payload);
  }

  static void encodeDecimal(ByteSink sink, BigDecimal value) {
    java.util.Objects.requireNonNull(value, "小数值缺失");
    byte[] payload = CanonicalValue.OfDecimal.canonicalDecimal(value)
        .toPlainString().getBytes(StandardCharsets.US_ASCII);
    sink.tag(TAG_DECIMAL);
    sink.length(payload.length);
    sink.raw(payload);
  }

  static void encodeBool(ByteSink sink, boolean value) {
    byte[] payload = (value ? "true" : "false").getBytes(StandardCharsets.US_ASCII);
    sink.tag(TAG_BOOL);
    sink.length(payload.length);
    sink.raw(payload);
  }

  static void encodeInstant(ByteSink sink, Instant value) {
    byte[] payload = Long.toString(value.toEpochMilli()).getBytes(StandardCharsets.US_ASCII);
    sink.tag(TAG_INSTANT);
    sink.length(payload.length);
    sink.raw(payload);
  }

  static void encodeNull(ByteSink sink) {
    sink.tag(TAG_NULL);
  }

  /**
   * 严格 UTF-8：拒绝非法高/低孤立代理项（不以替换字符制造碰撞）。
   * 字节与长度均来自精确编码，不猜长度。
   */
  static byte[] strictUtf8(String value) {
    java.util.Objects.requireNonNull(value, "字符串值缺失");
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (Character.isHighSurrogate(ch)) {
        // 合法代理对：高半后必须紧跟低半，成对跳过
        if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1)))
          throw new IllegalArgumentException("字符串含孤立高代理项，拒绝编码");
        i++;
      } else if (Character.isLowSurrogate(ch)) {
        // 走到这里的一定是未被高半配对的孤立低代理项
        throw new IllegalArgumentException("字符串含孤立低代理项，拒绝编码");
      }
    }
    return value.getBytes(StandardCharsets.UTF_8);
  }
}
