package com.gmweb.openapiimport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * OpenApiSchemaMapper 纯单元定向（D06 §3.5）：确定性映射表、nullable 三种唯一自动接受形式、
 * required/nullable 表、enum 展示规则与全部 fail-closed 拒绝码（含防御性 TOO_WIDE/TOO_DEEP，
 * 经手工构造树越过解析层限额触发）。零网络零持久化。
 */
class OpenApiSchemaMapperTest {

  private final OpenApiSchemaMapper mapper = new OpenApiSchemaMapper();
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void mapsDeterministicScalarArrayObjectAndDateFormats() {
    List<OpenApiSchemaMapper.Candidate> candidates = map("""
        {"type":"object","properties":{
          "s":{"type":"string"},"i":{"type":"integer"},"n":{"type":"number"},"b":{"type":"boolean"},
          "a":{"type":"array","items":{"type":"integer"}},
          "d":{"type":"string","format":"date"},"dt":{"type":"string","format":"date-time"},
          "o":{"type":"object","properties":{"x":{"type":"string"}}},
          "free":{"type":"object"},
          "pw":{"type":"string","format":"password"}}}
        """);
    // 行内 object 字段（o）整体映射 OBJECT，不展开其子字段（H03-OPENAPI-PREVIEW-ROWS-01）
    assertThat(candidates).extracting(OpenApiSchemaMapper.Candidate::physical)
        .containsExactly("s", "i", "n", "b", "a", "d", "dt", "o", "free", "pw");
    assertThat(candidates).extracting(OpenApiSchemaMapper.Candidate::valueType)
        .containsExactly("STRING", "INTEGER", "DECIMAL", "BOOLEAN", "ARRAY", "DATE", "DATETIME",
            "OBJECT", "OBJECT", "STRING");
    assertThat(candidates).allSatisfy(c -> assertThat(c.logical()).isEqualTo(c.physical()));
    assertThat(candidates).allSatisfy(c -> assertThat(c.nullable()).isFalse());
  }

  @Test
  void topLevelNonObjectSchemasProduceZeroCandidates() {
    assertThat(mapper.map(node("{\"type\":\"array\",\"items\":{\"type\":\"string\"}}"), "base")).isEmpty();
    assertThat(mapper.map(node("{\"type\":\"object\"}"), "base")).isEmpty();
    assertThat(mapper.map(null, "base")).isEmpty();
  }

  @Test
  void nullableThreeUniqueAutoAcceptFormsAreAccepted() {
    List<OpenApiSchemaMapper.Candidate> candidates = map("""
        {"type":"object","properties":{
          "a":{"anyOf":[{"type":"string"},{"type":"null"}]},
          "b":{"type":["string","null"]},
          "c":{"type":"string","nullable":true}}}
        """);
    assertThat(candidates).extracting(OpenApiSchemaMapper.Candidate::physical)
        .containsExactly("a", "b", "c");
    assertThat(candidates).allSatisfy(c -> {
      assertThat(c.valueType()).isEqualTo("STRING");
      assertThat(c.nullable()).isTrue();
    });
  }

  @Test
  void polymorphicFormsAreRejected() {
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{\"oneOf\":[{\"type\":\"integer\"},{\"type\":\"string\"}]}}}",
        OpenApiSchemaMapper.CODE_POLYMORPHIC);
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{\"anyOf\":[{\"type\":\"integer\"},{\"type\":\"string\"}]}}}",
        OpenApiSchemaMapper.CODE_POLYMORPHIC);
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{\"type\":[\"string\",\"integer\"]}}}",
        OpenApiSchemaMapper.CODE_POLYMORPHIC);
  }

  @Test
  void requiredNullableTableIsFollowed() {
    // required+nullable 冲突拒绝；非 required 可空 true；未声明 false；required 无声明 false
    rejected("{\"type\":\"object\",\"required\":[\"p\"],\"properties\":{\"p\":{\"type\":\"string\",\"nullable\":true}}}",
        OpenApiSchemaMapper.CODE_NULLABLE_REQUIRED_CONFLICT);
    List<OpenApiSchemaMapper.Candidate> candidates = map("""
        {"type":"object","required":["d"],"properties":{
          "b":{"type":"string","nullable":true},"c":{"type":"string"},"d":{"type":"string"}}}
        """);
    assertThat(candidates.get(0).nullable()).isTrue();
    assertThat(candidates.get(1).nullable()).isFalse();
    assertThat(candidates.get(2).nullable()).isFalse();
  }

  @Test
  void arrayObjectDynamicKeysUntypedAndFormatsFailClosed() {
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}}}}}}",
        OpenApiSchemaMapper.CODE_ARRAY_OF_OBJECTS);
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"array\"}}}",
        OpenApiSchemaMapper.CODE_UNTYPED);
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"}}}}",
        OpenApiSchemaMapper.CODE_DYNAMIC_KEYS);
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{}}}",
        OpenApiSchemaMapper.CODE_UNTYPED);
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"string\",\"format\":\"byte\"}}}",
        OpenApiSchemaMapper.CODE_UNSUPPORTED_FORMAT);
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"string\",\"format\":\"binary\"}}}",
        OpenApiSchemaMapper.CODE_UNSUPPORTED_FORMAT);
    rejected("{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"array\",\"items\":{\"type\":\"string\",\"format\":\"byte\"}}}}",
        OpenApiSchemaMapper.CODE_UNSUPPORTED_FORMAT);
  }

  @Test
  void enumDisplayFollowsTwentyValueRule() {
    List<OpenApiSchemaMapper.Candidate> small = map("""
        {"type":"object","properties":{"p":{"type":"string","enum":["a","b","c"]}}}
        """);
    assertThat(small.get(0).enumValues()).containsExactly("a", "b", "c");
    assertThat(small.get(0).enumValueCount()).isEqualTo(3);
    StringBuilder many = new StringBuilder("[");
    for (int i = 0; i < 21; i++) {
      many.append(i > 0 ? "," : "").append("\"v").append(i).append("\"");
    }
    many.append("]");
    List<OpenApiSchemaMapper.Candidate> large = map("""
        {"type":"object","properties":{"p":{"type":"string","enum":%s}}}
        """.formatted(many));
    assertThat(large.get(0).enumValues()).isNull();
    assertThat(large.get(0).enumValueCount()).isEqualTo(21);
  }

  @Test
  void invalidPropertyNamesFailClosedWithoutOriginalText() {
    OpenApiSchemaMapper.MappingRejectException dotted = expectReject(
        "{\"type\":\"object\",\"properties\":{\"a.b\":{\"type\":\"string\"}}}");
    assertThat(dotted.failure().code()).isEqualTo(OpenApiSchemaMapper.CODE_NAME_INVALID);
    assertThat(dotted.failure().keyDigest())
        .isEqualTo(OpenApiDigests.sha256Hex("a.b"));
    assertThat(dotted.failure().nodePath()).isEqualTo("base.properties[0]");
    rejected("{\"type\":\"object\",\"properties\":{\"中文\":{\"type\":\"string\"}}}",
        OpenApiSchemaMapper.CODE_NAME_INVALID);
  }

  @Test
  void allOfMergeAcceptsSameTypeAndRejectsConflict() {
    List<OpenApiSchemaMapper.Candidate> merged = map("""
        {"type":"object","allOf":[
          {"type":"object","properties":{"p":{"type":"integer"}}},
          {"type":"object","properties":{"p":{"type":"integer"}}}]}
        """);
    assertThat(merged).hasSize(1);
    assertThat(merged.get(0).valueType()).isEqualTo("INTEGER");
    rejected("""
        {"type":"object","allOf":[
          {"type":"object","properties":{"p":{"type":"integer"}}},
          {"type":"object","properties":{"p":{"type":"string"}}}]}
        """, OpenApiSchemaMapper.CODE_CONFLICT);
  }

  @Test
  void defensiveWideAndDeepGuardsFireBeyondLimits() {
    StringBuilder wide = new StringBuilder("{\"type\":\"object\",\"properties\":{");
    for (int i = 0; i < 201; i++) {
      wide.append(i > 0 ? "," : "").append("\"f").append(i).append("\":{\"type\":\"string\"}");
    }
    wide.append("}}");
    rejected(wide.toString(), OpenApiSchemaMapper.CODE_TOO_WIDE);

    // 嵌套 object 不再展开（行内整体 OBJECT），深度防御经 allOf 嵌套链触发
    StringBuilder deep = new StringBuilder("{\"type\":\"string\"}");
    for (int i = 0; i < OpenApiSchemaMapper.MAX_DEPTH + 1; i++) {
      deep.insert(0, "{\"type\":\"object\",\"allOf\":[")
          .append("]}");
    }
    rejected(deep.toString(), OpenApiSchemaMapper.CODE_TOO_DEEP);
  }

  // ---- 辅助 ----

  private List<OpenApiSchemaMapper.Candidate> map(String schemaJson) {
    return mapper.map(node(schemaJson), "base");
  }

  private void rejected(String schemaJson, String expectedCode) {
    OpenApiSchemaMapper.MappingRejectException exception = expectReject(schemaJson);
    assertThat(exception.failure().code()).isEqualTo(expectedCode);
    assertThat(exception.failure().nodePath()).startsWith("base").doesNotContain("/");
  }

  private OpenApiSchemaMapper.MappingRejectException expectReject(String schemaJson) {
    try {
      mapper.map(node(schemaJson), "base");
    } catch (OpenApiSchemaMapper.MappingRejectException e) {
      return e;
    }
    throw new AssertionError("expected mapping rejection for fixture");
  }

  /** JSON 夹具 → 受限内存树（测试专用转换，不参与生产链路）。 */
  private OpenApiNode node(String document) {
    try {
      return convert(json.readTree(document));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private OpenApiNode convert(JsonNode node) {
    if (node.isObject()) {
      Map<String, OpenApiNode> fields = new LinkedHashMap<>();
      Iterator<Map.Entry<String, JsonNode>> iterator = node.fields();
      while (iterator.hasNext()) {
        Map.Entry<String, JsonNode> entry = iterator.next();
        fields.put(entry.getKey(), convert(entry.getValue()));
      }
      return OpenApiNode.object(1, fields);
    }
    if (node.isArray()) {
      List<OpenApiNode> items = new java.util.ArrayList<>();
      node.forEach(item -> items.add(convert(item)));
      return OpenApiNode.array(1, items);
    }
    if (node.isTextual()) {
      return OpenApiNode.string(1, node.asText());
    }
    if (node.isNumber()) {
      return OpenApiNode.number(1, node.asText());
    }
    if (node.isBoolean()) {
      return OpenApiNode.bool(1, node.asText());
    }
    return OpenApiNode.nullNode(1);
  }
}
