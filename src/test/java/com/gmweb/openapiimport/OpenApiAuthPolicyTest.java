package com.gmweb.openapiimport;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 鉴权子集纯单测（D06 §3.4）：支持子集判定、结构白名单投影、security 要求评估
 * （全局/operation 语义相同、显式空数组、缺失/不支持 scheme、畸形结构 fail closed）。
 * 结构无依赖证据：唯一构造器无任何 IO 协作者参数。
 */
class OpenApiAuthPolicyTest {

  private final OpenApiAuthMapper auth = new OpenApiAuthMapper();

  @Test
  void constructorHasNoIoCollaborators() {
    assertThat(OpenApiAuthMapper.class.getConstructors()).hasSize(1);
    assertThat(OpenApiAuthMapper.class.getConstructors()[0].getParameterCount()).isZero();
    assertThat(java.net.http.HttpClient.class.isAssignableFrom(OpenApiAuthMapper.class)).isFalse();
    for (var field : OpenApiAuthMapper.class.getDeclaredFields()) {
      assertThat(field.getType().getName()).doesNotContain("HttpClient").doesNotContain("Socket");
    }
  }

  @Test
  void supportedSubsetMatchesApiKeyHeaderAndHttpBearerOnly() {
    assertThat(supported(apiKey("header"))).isTrue();
    assertThat(supported(bearer("bearer"))).isTrue();
    assertThat(supported(bearer("Bearer"))).isTrue();
    assertThat(supported(apiKey("query"))).isFalse();
    assertThat(supported(apiKey("cookie"))).isFalse();
    assertThat(supported(scheme("http", null, null, "basic"))).isFalse();
    assertThat(supported(scheme("http", null, null, null))).isFalse();
    assertThat(supported(scheme("oauth2", null, null, null))).isFalse();
    assertThat(supported(scheme("openIdConnect", null, null, null))).isFalse();
    assertThat(supported(scheme("mutualTLS", null, null, null))).isFalse();
    // 非字符串/缺失 type 不支持，不降级 NONE
    assertThat(supported(scheme(null, null, null, null))).isFalse();
  }

  /** V01 AUTH-01：apiKey 必需非空字符串 name，缺失/非字符串/空串/空白一律不支持。 */
  @Test
  void apiKeySchemeRequiresNonEmptyStringName() {
    assertThat(supported(scheme("apiKey", null, "header", null))).isFalse();
    assertThat(supported(scheme("apiKey", "", "header", null))).isFalse();
    assertThat(supported(scheme("apiKey", "  ", "header", null))).isFalse();
    // name 为数字（非字符串）时 stringField 取不到 → 不支持
    java.util.Map<String, OpenApiNode> numeric = new java.util.LinkedHashMap<>();
    numeric.put("type", string("apiKey"));
    numeric.put("name", OpenApiNode.number(1, "123"));
    numeric.put("in", string("header"));
    assertThat(supported(node(numeric))).isFalse();
    // x- 命名的合法 scheme 仍按结构支持，不按前缀删除
    Map<String, OpenApiAuthMapper.SchemeProjection> xNamed = auth.extractSchemes(
        rootWithSchemes(Map.of("x-legacy-key", scheme("apiKey", "X-Key", "header", null))));
    assertThat(xNamed.get("x-legacy-key").supported()).isTrue();
  }

  /** V01 AUTH-01：要求值必须是合法字符串数组；null/数字/对象/含非字符串元素 fail closed。 */
  @Test
  void malformedRequirementValueFailsClosedWithoutRawNameOrValue() {
    Map<String, OpenApiAuthMapper.SchemeProjection> schemes = Map.of(
        "key", new OpenApiAuthMapper.SchemeProjection("key", "apiKey", "X-Key", "header", null, true));
    java.util.Map<String, OpenApiNode> bad = new java.util.LinkedHashMap<>();
    bad.put("sec-NAME-LEAK", OpenApiNode.nullNode(1));
    OpenApiAuthMapper.RequirementFailure nullValue =
        auth.evaluate(array(object(bad)), schemes, "document");
    assertThat(nullValue.code()).isEqualTo("OPENAPI_SHAPE_INVALID");
    assertThat(nullValue.nodePath()).isEqualTo("document.security[0]");
    assertThat(nullValue.keyDigest()).isEqualTo(OpenApiDigests.sha256Hex("sec-NAME-LEAK"));

    java.util.Map<String, OpenApiNode> numeric = new java.util.LinkedHashMap<>();
    numeric.put("key", OpenApiNode.number(1, "123"));
    assertThat(auth.evaluate(array(object(numeric)), schemes, "document").code())
        .isEqualTo("OPENAPI_SHAPE_INVALID");

    java.util.Map<String, OpenApiNode> objValue = new java.util.LinkedHashMap<>();
    objValue.put("key", object(Map.of()));
    assertThat(auth.evaluate(array(object(objValue)), schemes, "document").code())
        .isEqualTo("OPENAPI_SHAPE_INVALID");

    java.util.Map<String, OpenApiNode> mixed = new java.util.LinkedHashMap<>();
    mixed.put("key", array(string("a"), OpenApiNode.nullNode(1)));
    assertThat(auth.evaluate(array(object(mixed)), schemes, "document").code())
        .isEqualTo("OPENAPI_SHAPE_INVALID");

    // 失败表示不含原始 scheme 名/值：toString 只含固定码与序数 nodePath
    assertThat(nullValue.toString()).doesNotContain("sec-NAME-LEAK").doesNotContain("X-Key");
  }

  @Test
  void projectionExtractsOnlyWhitelistStructureFields() {
    OpenApiNode scheme = node(Map.of(
        "type", string("apiKey"),
        "name", string("X-Key"),
        "in", string("header"),
        "description", string("token sk-live-PROJ-LEAK"),
        "example", string("sk-live-PROJ-LEAK"),
        "x-vendor-hint", string("sk-live-PROJ-LEAK2")));
    OpenApiAuthMapper.SchemeProjection projection =
        auth.extractSchemes(rootWithSchemes(Map.of("key", scheme))).get("key");
    assertThat(projection.type()).isEqualTo("apiKey");
    assertThat(projection.name()).isEqualTo("X-Key");
    assertThat(projection.in()).isEqualTo("header");
    assertThat(projection.scheme()).isNull();
    assertThat(projection.supported()).isTrue();
    // description/example/x- 子树值不在投影的任何字段或 toString 中
    assertThat(projection.toString()).doesNotContain("sk-live-PROJ-LEAK");
  }

  @Test
  void emptyAndAbsentRequirementsPass() {
    assertThat(auth.evaluate(null, Map.of(), "document")).isNull();
    OpenApiNode empty = array();
    assertThat(auth.evaluate(empty, Map.of(), "document")).isNull();
  }

  @Test
  void missingOrUnsupportedReferencedSchemeFailsWithDigest() {
    Map<String, OpenApiAuthMapper.SchemeProjection> schemes = Map.of(
        "key", new OpenApiAuthMapper.SchemeProjection("key", "apiKey", "X-Key", "header", null, true));
    OpenApiNode requirements = array(object(Map.of("ghost", array())));
    OpenApiAuthMapper.RequirementFailure failure = auth.evaluate(requirements, schemes, "document");
    assertThat(failure.code()).isEqualTo("OPENAPI_AUTH_UNSUPPORTED");
    assertThat(failure.nodePath()).isEqualTo("document.security[0]");
    assertThat(failure.keyDigest()).isEqualTo(OpenApiDigests.sha256Hex("ghost"));

    OpenApiNode legacy = array(object(Map.of("legacy", array())));
    OpenApiAuthMapper.RequirementFailure unsupported =
        auth.evaluate(legacy, Map.of("legacy", new OpenApiAuthMapper.SchemeProjection(
            "legacy", "http", null, null, "basic", false)), "paths[0].get");
    assertThat(unsupported.code()).isEqualTo("OPENAPI_AUTH_UNSUPPORTED");
    assertThat(unsupported.nodePath()).isEqualTo("paths[0].get.security[0]");
    assertThat(unsupported.keyDigest()).isEqualTo(OpenApiDigests.sha256Hex("legacy"));
  }

  @Test
  void malformedSecurityStructureFailsClosed() {
    OpenApiNode notArray = object(Map.of("key", array()));
    assertThat(auth.evaluate(notArray, Map.of(), "document").code()).isEqualTo("OPENAPI_SHAPE_INVALID");
    OpenApiNode itemNotObject = array(string("key"));
    assertThat(auth.evaluate(itemNotObject, Map.of(), "document").code()).isEqualTo("OPENAPI_SHAPE_INVALID");
  }

  @Test
  void referencedSupportedSchemesPass() {
    Map<String, OpenApiAuthMapper.SchemeProjection> schemes = Map.of(
        "key", new OpenApiAuthMapper.SchemeProjection("key", "apiKey", "X-Key", "header", null, true),
        "token", new OpenApiAuthMapper.SchemeProjection("token", "http", null, null, "bearer", true));
    OpenApiNode requirements = array(object(Map.of("key", array())), object(Map.of("token", array())));
    assertThat(auth.evaluate(requirements, schemes, "document")).isNull();
  }

  // ---- fixture helpers ----

  private boolean supported(OpenApiNode scheme) {
    Map<String, OpenApiAuthMapper.SchemeProjection> schemes =
        auth.extractSchemes(rootWithSchemes(Map.of("key", scheme)));
    return schemes.get("key").supported();
  }

  private OpenApiNode apiKey(String in) {
    return scheme("apiKey", "X-Key", in, null);
  }

  private OpenApiNode bearer(String schemeValue) {
    return scheme("http", null, null, schemeValue);
  }

  private OpenApiNode scheme(String type, String name, String in, String schemeValue) {
    java.util.Map<String, OpenApiNode> fields = new java.util.LinkedHashMap<>();
    if (type != null) {
      fields.put("type", string(type));
    }
    if (name != null) {
      fields.put("name", string(name));
    }
    if (in != null) {
      fields.put("in", string(in));
    }
    if (schemeValue != null) {
      fields.put("scheme", string(schemeValue));
    }
    return node(fields);
  }

  private OpenApiNode rootWithSchemes(Map<String, OpenApiNode> schemes) {
    return node(Map.of("components", node(Map.of("securitySchemes", node(schemes)))));
  }

  private OpenApiNode node(Map<String, OpenApiNode> fields) {
    return OpenApiNode.object(1, fields);
  }

  private OpenApiNode string(String value) {
    return OpenApiNode.string(1, value);
  }

  private OpenApiNode array(OpenApiNode... items) {
    return OpenApiNode.array(1, java.util.Arrays.asList(items));
  }

  private OpenApiNode object(Map<String, OpenApiNode> fields) {
    return node(fields);
  }
}
