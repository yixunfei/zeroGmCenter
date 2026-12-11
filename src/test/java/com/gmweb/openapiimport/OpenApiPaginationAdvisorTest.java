package com.gmweb.openapiimport;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * OpenApiPaginationAdvisor 纯单元定向（D06 §3.6）：参数启发式只用于高亮、响应字段候选
 * kind 全集、嵌套点路径、多候选全列出；动态 keys/组合 schema 不参与建议。零网络零持久化。
 */
class OpenApiPaginationAdvisorTest {

  private final OpenApiPaginationAdvisor advisor = new OpenApiPaginationAdvisor();
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void parameterHeuristicsHighlightOnlyKnownNames() {
    OpenApiNode operation = node("""
        {"parameters":[
          {"name":"page","in":"query"},{"name":"pageNo","in":"query"},{"name":"pageNumber","in":"query"},
          {"name":"offset","in":"query"},{"name":"limit","in":"query"},{"name":"pageSize","in":"query"},
          {"name":"perPage","in":"query"},{"name":"cursor","in":"query"},{"name":"nextToken","in":"query"},
          {"name":"next_cursor","in":"query"},{"name":"q","in":"query"},{"name":"gameId","in":"path"},
          {"name":123},{"noName":{"type":"string"}}]}
        """);
    OpenApiPaginationAdvisor.Hints hints = advisor.advise(operation, null);
    assertThat(hints.paramCandidates()).extracting(h -> h.name() + ":" + h.kind())
        .containsExactly("page:page", "pageNo:page", "pageNumber:page", "offset:offset",
            "limit:limit", "pageSize:limit", "perPage:limit", "cursor:cursor",
            "nextToken:cursor", "next_cursor:cursor");
    assertThat(hints.paramCandidates()).allSatisfy(h -> assertThat(h.in()).isEqualTo("query"));
  }

  @Test
  void responseFieldCandidatesListEveryKindForStringProperties() {
    OpenApiNode schema = node("""
        {"type":"object","properties":{
          "items":{"type":"array","items":{"type":"string"}},
          "has_next":{"type":"boolean"},
          "page":{"type":"integer"},
          "next":{"type":"string"},
          "meta":{"type":"object","properties":{"next_cursor":{"type":"string"}}},
          "poly":{"oneOf":[{"type":"string"}]},
          "dyn":{"type":"object","additionalProperties":{"type":"string"}},
          "noItems":{"type":"array"}}}
        """);
    OpenApiPaginationAdvisor.Hints hints = advisor.advise(node("{}"), schema);
    assertThat(hints.responseFieldCandidates())
        .extracting(h -> h.dotPath() + ":" + h.kind())
        .containsExactly("items:items", "has_next:hasNext", "next:cursor", "next:pageEcho",
            "next:offsetEcho", "meta.next_cursor:cursor", "meta.next_cursor:pageEcho",
            "meta.next_cursor:offsetEcho");
  }

  @Test
  void nullOrNonObjectInputsProduceEmptyHints() {
    OpenApiPaginationAdvisor.Hints hints = advisor.advise(null, null);
    assertThat(hints.paramCandidates()).isEmpty();
    assertThat(hints.responseFieldCandidates()).isEmpty();
  }

  // ---- 辅助 ----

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
      List<OpenApiNode> items = new ArrayList<>();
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
