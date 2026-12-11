package com.gmweb.openapiimport;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Parser 正例与限额/形状反例（D01 验收映射：P4、N3、N4、N5、N6、N24、N25 a1/a2、
 * 未知字段单一策略、编码与多文档/合并键/自定义 tag/别名资源边界）。
 */
class OpenApiDocumentParserTest {

    // ---- 正例 ----

    @Test
    void p4Yaml303ParsesAndFourPointersResolvable() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.P4_YAML);
        assertThat(result.openapiVersion()).isEqualTo("3.0.3");
        assertThat(result.documentSha256()).hasSize(64);
        assertThat(result.documentBytes()).isGreaterThan(0);
        OpenApiRefResolver resolver = new OpenApiRefResolver(OpenApiParseLimits.defaults());
        assertThat(resolver.resolvePointer(result.resolvedRoot(), "#/components/parameters/PageParam")).isNotNull();
        assertThat(resolver.resolvePointer(result.resolvedRoot(), "#/components/responses/PlayerList")).isNotNull();
        assertThat(resolver.resolvePointer(result.resolvedRoot(), "#/components/schemas/PlayerPage")).isNotNull();
        assertThat(resolver.resolvePointer(result.resolvedRoot(), "#/components/schemas/Player")).isNotNull();
    }

    @Test
    void yaml310WithNullableTypeArrayParses() {
        String doc = """
                openapi: 3.1.0
                paths:
                  /players:
                    get:
                      responses:
                        '200':
                          description: ok
                          content:
                            application/json:
                              schema:
                                type: [string, "null"]
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        assertThat(result.openapiVersion()).isEqualTo("3.1.0");
        assertThat(result.index().getOperations()).isEqualTo(1);
    }

    @Test
    void json303Parses() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.MULTI_GET_JSON);
        assertThat(result.openapiVersion()).isEqualTo("3.0.3");
    }

    @Test
    void bomStripped() {
        byte[] bytes = TestDocuments.P4_YAML.getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[bytes.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(bytes, 0, withBom, 3, bytes.length);
        OpenApiParseResult result = new OpenApiDocumentParser().parse(withBom);
        assertThat(result.openapiVersion()).isEqualTo("3.0.3");
    }

    // ---- N24 / N25 a1 / a2：文档级计数，无 operation 摘要 ----

    @Test
    void n24MultiGetCountsAllOperations() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.MULTI_GET_JSON);
        assertThat(result.index().operations()).isEqualTo(2);
        assertThat(result.index().getOperations()).isEqualTo(2);
        assertThat(result.index().operationsWithOperationId()).isEqualTo(2);
    }

    @Test
    void n25a1EmptyPathsCountsZero() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.EMPTY_PATHS_JSON);
        assertThat(result.index().operations()).isEqualTo(0);
        assertThat(result.index().getOperations()).isEqualTo(0);
        assertThat(result.index().operationsWithOperationId()).isEqualTo(0);
    }

    @Test
    void n25a2SinglePostWithOperationIdCountsOneZeroOne() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.SINGLE_POST_JSON);
        assertThat(result.index().operations()).isEqualTo(1);
        assertThat(result.index().getOperations()).isEqualTo(0);
        assertThat(result.index().operationsWithOperationId()).isEqualTo(1);
    }

    // ---- N3：字节上限，计数流最多读 max+1 ----

    @Test
    void n3TooLargeStopsReadingAtMaxPlusOne() throws IOException {
        StringBuilder padding = new StringBuilder();
        padding.append("{\"openapi\":\"3.0.3\",\"paths\":{},\"x-pad\":\"");
        while (padding.length() < 70 * 1024 + 500) {
            padding.append('a');
        }
        padding.append("\"}");
        byte[] bytes = padding.toString().getBytes(StandardCharsets.UTF_8);
        TestDocuments.CountingInputStream stream = new TestDocuments.CountingInputStream(bytes);
        OpenApiParseLimits limits = TestDocuments.limitedBytes(64 * 1024);
        assertThatThrownBy(() -> new OpenApiDocumentParser(limits).parse(stream))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_INPUT_TOO_LARGE));
        // 计数流证明：最多读取 max+1 即停止，不为摘要读完整超限文档
        assertThat(stream.consumedFromSource()).isEqualTo(64 * 1024L + 1);
    }

    @Test
    void n3BoundaryMaxBytesAccepted() {
        StringBuilder sb = new StringBuilder("{\"openapi\":\"3.0.3\",\"paths\":{},\"x-pad\":\"");
        while (sb.length() < 64 * 1024 - 4) {
            sb.append('a');
        }
        sb.append("\"}");
        OpenApiParseResult result = TestDocuments.parse(sb.toString(), TestDocuments.limitedBytes(64 * 1024));
        assertThat(result.documentBytes()).isEqualTo(sb.length());
    }

    // ---- N4：深度 64 边界 / 65 越界 ----

    @Test
    void n4Depth65Rejected() {
        assertThatThrownBy(() -> TestDocuments.parse(TestDocuments.nestedJson(65)))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    assertThat(e.diagnostic().code())
                            .isEqualTo(OpenApiErrorCode.OPENAPI_PARSE_DEPTH_EXCEEDED);
                    assertThat(e.diagnostic().nodePath()).isNotNull();
                });
    }

    @Test
    void n4Depth64Accepted() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.nestedJson(64));
        assertThat(result.openapiVersion()).isEqualTo("3.0.3");
    }

    // ---- N5：数量上限边界 / 越界 ----

    @Test
    void n5Paths201Rejected() {
        assertThatThrownBy(() -> TestDocuments.parse(TestDocuments.pathsDoc(201)))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_LIMIT_PATHS_EXCEEDED);
                    assertThat(e.diagnostic().limit()).isEqualTo(200);
                    assertThat(e.diagnostic().foundFirst()).isEqualTo(201);
                });
    }

    @Test
    void n5Paths200Accepted() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.pathsDoc(200));
        assertThat(result.paths()).isEqualTo(200);
        assertThat(result.index().operations()).isEqualTo(200);
    }

    @Test
    void n5Schemas501RejectedAnd500Accepted() {
        assertThatThrownBy(() -> TestDocuments.parse(TestDocuments.schemasDoc(501)))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_LIMIT_SCHEMAS_EXCEEDED));
        OpenApiParseResult ok = TestDocuments.parse(TestDocuments.schemasDoc(500));
        assertThat(ok.schemas()).isEqualTo(500);
    }

    @Test
    void n5ComponentParameters501Rejected() {
        assertThatThrownBy(() -> TestDocuments.parse(TestDocuments.componentParametersDoc(501)))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_LIMIT_PARAMETERS_EXCEEDED));
    }

    @Test
    void n5PropertiesPerSchema201RejectedAnd200Accepted() {
        assertThatThrownBy(() -> TestDocuments.parse(TestDocuments.propertiesDoc(201)))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_LIMIT_SCHEMAS_EXCEEDED));
        OpenApiParseResult ok = TestDocuments.parse(TestDocuments.propertiesDoc(200));
        assertThat(ok.schemas()).isEqualTo(1);
    }

    @Test
    void n5Operations1001RejectedAnd1000Accepted() {
        assertThatThrownBy(() -> TestDocuments.parse(TestDocuments.operationsDoc(1001)))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_LIMIT_OPERATIONS_EXCEEDED));
        OpenApiParseResult ok = TestDocuments.parse(TestDocuments.operationsDoc(1000));
        assertThat(ok.index().operations()).isEqualTo(1000);
    }

    @Test
    void n5OperationParameters51RejectedAnd50Accepted() {
        assertThatThrownBy(() -> TestDocuments.parse(TestDocuments.paramsDoc(51)))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_LIMIT_PARAMETERS_EXCEEDED));
        OpenApiParseResult ok = TestDocuments.parse(TestDocuments.paramsDoc(50));
        assertThat(ok.index().operations()).isEqualTo(1);
    }

    // ---- N6：重复键（JSON 与 YAML 变体），键仅以 keyDigest 出现 ----

    @Test
    void n6DuplicateKeyJsonRejected() {
        String doc = "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"a\"},\"info\":{\"title\":\"b\"},\"paths\":{}}";
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_PARSE_DUPLICATE_KEY);
                    assertThat(e.diagnostic().keyDigest())
                            .isEqualTo(OpenApiDigests.sha256Hex("info"));
                    assertThat(e.diagnostic().line()).isNotNull();
                });
    }

    @Test
    void n6DuplicateKeyYamlRejected() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                info:
                  title: a
                info:
                  title: b
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_PARSE_DUPLICATE_KEY);
                    assertThat(e.diagnostic().keyDigest()).isEqualTo(OpenApiDigests.sha256Hex("info"));
                });
    }

    // ---- 版本与关键形状 ----

    @Test
    void swagger20AndUnknownVersionRejected() {
        assertThatThrownBy(() -> TestDocuments.parse("{\"swagger\":\"2.0\",\"paths\":{}}"))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_VERSION_UNSUPPORTED));
        assertThatThrownBy(() -> TestDocuments.parse("{\"openapi\":\"3.0.4\",\"paths\":{}}"))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_VERSION_UNSUPPORTED));
    }

    @Test
    void shapeInvalidWhenOpenapiNonStringOrPathsMissingOrNonObject() {
        assertThatThrownBy(() -> TestDocuments.parse("{\"openapi\":3,\"paths\":{}}"))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_SHAPE_INVALID));
        assertThatThrownBy(() -> TestDocuments.parse("{\"openapi\":\"3.0.3\"}"))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_SHAPE_INVALID));
        assertThatThrownBy(() -> TestDocuments.parse("{\"openapi\":\"3.0.3\",\"paths\":[]}"))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_SHAPE_INVALID));
    }

    // ---- 编码 ----

    @Test
    void utf16BomRejected() {
        byte[] utf16 = TestDocuments.P4_YAML.getBytes(StandardCharsets.UTF_16BE);
        byte[] withBom = new byte[utf16.length + 2];
        withBom[0] = (byte) 0xFE;
        withBom[1] = (byte) 0xFF;
        System.arraycopy(utf16, 0, withBom, 2, utf16.length);
        assertThatThrownBy(() -> new OpenApiDocumentParser().parse(withBom))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_ENCODING_UNSUPPORTED));
    }

    @Test
    void invalidUtf8Rejected() {
        byte[] invalid = {(0x7F), (byte) 0x80, (byte) 0xFF};
        assertThatThrownBy(() -> new OpenApiDocumentParser().parse(invalid))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_ENCODING_UNSUPPORTED));
    }

    // ---- YAML 安全子集 ----

    @Test
    void multiDocumentYamlRejected() {
        String yaml = "openapi: 3.0.3\npaths: {}\n---\nopenapi: 3.0.3\npaths: {}\n";
        assertThatThrownBy(() -> TestDocuments.parse(yaml))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_MULTI_DOC));
    }

    @Test
    void mergeKeyRejected() {
        String yaml = """
                openapi: 3.0.3
                x-base: &base
                  a: 1
                paths: {}
                x-merged:
                  <<: *base
                """;
        assertThatThrownBy(() -> TestDocuments.parse(yaml))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_SHAPE_INVALID));
    }

    @Test
    void customTagRejected() {
        String yaml = """
                openapi: 3.0.3
                paths: {}
                x-value: !!python/object:object {}
                """;
        assertThatThrownBy(() -> TestDocuments.parse(yaml))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_SHAPE_INVALID));
    }

    @Test
    void yamlAliasCycleRejected() {
        String yaml = """
                openapi: 3.0.3
                paths: {}
                x-loop: &loop
                  child: *loop
                """;
        assertThatThrownBy(() -> TestDocuments.parse(yaml))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_CYCLE));
    }

    @Test
    void yamlAliasExpansionBoundedByNodeBudget() {
        // 100 项列表锚点被复用 100 次 → 物化节点远超 300 的预算；证明缓存不绕过物化成本
        StringBuilder list = new StringBuilder("[");
        for (int i = 0; i < 100; i++) {
            if (i > 0) {
                list.append(',');
            }
            list.append(i);
        }
        list.append(']');
        StringBuilder sb = new StringBuilder();
        sb.append("openapi: 3.0.3\npaths: {}\nx-items: &items ").append(list).append('\n');
        for (int i = 0; i < 100; i++) {
            sb.append("x-use").append(i).append(": *items\n");
        }
        OpenApiParseLimits small = OpenApiParseLimits.builder().refMaxMaterializedNodes(300).build();
        assertThatThrownBy(() -> TestDocuments.parse(sb.toString(), small))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED));
    }

    // ---- 未知字段与 x- 扩展：忽略并计数，不进入错误 ----

    @Test
    void unknownFieldsAndExtensionsIgnoredAndCounted() {
        String doc = """
                openapi: 3.0.3
                x-vendor-hint: sk-live-SECOND456
                futureField:
                  nested: value
                paths:
                  /players:
                    get:
                      x-op-hint: 1
                      responses:
                        '200':
                          description: ok
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        // x-vendor-hint、futureField、futureField.nested、x-op-hint 均为非结构键（含未知子树内键）
        assertThat(result.ignoredUnknownFields()).isEqualTo(4);
        assertThat(result.ignoredUnknownFieldNames()).contains("x-vendor-hint", "futureField", "x-op-hint");
        // 忽略子树中的哨兵值不出现在异常与结果安全表示中
        assertThat(String.valueOf(result)).doesNotContain("sk-live-SECOND456");
    }

    @Test
    void unknownFieldInsideSecuritySchemesIgnoredAndDocStillParses() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  securitySchemes:
                    key:
                      type: apiKey
                      name: X-Key
                      in: header
                      example: sk-live-SECRET123
                      x-vendor-hint: sk-live-SECOND456
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        assertThat(result.ignoredUnknownFields()).isEqualTo(1);
        assertThat(result.ignoredUnknownFieldNames()).containsExactly("x-vendor-hint");
        assertThat(result.schemas()).isEqualTo(0);
    }

    // ---- 结果安全表示 ----

    @Test
    void resultToStringCarriesNoDocumentText() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.P4_YAML);
        assertThat(result.toString()).doesNotContain("/players").doesNotContain("Player");
    }

    // ---- CORE-UTF8-01：多字节 UTF-8 只传有效字符范围 ----

    @Test
    void utf8MultibyteYamlJsonAndBomAccepted() {
        OpenApiParseResult yaml = TestDocuments.parse("openapi: 3.0.3\ninfo: {title: 玩家}\npaths: {}\n");
        assertThat(yaml.openapiVersion()).isEqualTo("3.0.3");
        OpenApiParseResult json = TestDocuments.parse(
                "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"玩家\"},\"paths\":{}}");
        assertThat(json.openapiVersion()).isEqualTo("3.0.3");
        byte[] bomYaml = "openapi: 3.0.3\ninfo: {title: 玩家}\npaths: {}\n"
                .getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[bomYaml.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(bomYaml, 0, withBom, 3, bomYaml.length);
        OpenApiParseResult result = new OpenApiDocumentParser().parse(withBom);
        assertThat(result.openapiVersion()).isEqualTo("3.0.3");
        // 原始上传字节摘要保持准确（含 BOM 的完整字节）
        assertThat(result.documentSha256()).isEqualTo(OpenApiDigests.sha256Hex(withBom));
    }

    @Test
    void designP4OriginalVerbatimParses() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.P4_YAML_ORIGINAL);
        assertThat(result.openapiVersion()).isEqualTo("3.0.3");
        // 中文 description 进入解析视图（响应候选可用的结构依据）
        OpenApiNode description = result.resolvedRoot().field("components").field("responses")
                .field("PlayerList").field("description");
        assertThat(description).isNotNull();
        assertThat(description.scalarText()).isEqualTo("分页玩家列表");
        assertThat(result.documentSha256()).hasSize(64);
    }

    // ---- CORE-INPUT-01：严格单文档 JSON 与空 YAML 稳定诊断 ----

    @Test
    void jsonTrailingTokensRejected() {
        String base = "{\"openapi\":\"3.0.3\",\"paths\":{}}";
        for (String tail : new String[]{" {}", " INVALID", " //note", " [1]"}) {
            assertThatThrownBy(() -> TestDocuments.parse(base + tail))
                    .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                            assertThat(e.diagnostic().code())
                                    .isEqualTo(OpenApiErrorCode.OPENAPI_INPUT_NOT_JSON));
        }
    }

    @Test
    void emptyWhitespaceAndCommentOnlyYamlStableRejected() {
        for (String doc : new String[]{"", "   \n  \t", "# only a comment\n"}) {
            assertThatThrownBy(() -> TestDocuments.parse(doc))
                    .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                        assertThat(e).isInstanceOf(OpenApiParseException.class); // 非未受控 NPE
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_INPUT_NOT_YAML);
                    });
        }
    }

    // ---- CORE-YAML12-01：YAML 1.2 核心隐式类型 ----

    @Test
    void yaml12YesIsStringNotBoolean() {
        OpenApiParseResult result = TestDocuments.parse(
                "openapi: 3.1.0\npaths:\n  /a:\n    get: {operationId: yes}\n");
        OpenApiNode operationId = result.index().entries().get(0).node().field("operationId");
        assertThat(operationId.kind()).isEqualTo(OpenApiNode.Kind.STRING);
        assertThat(result.index().operationsWithOperationId()).isEqualTo(1);
    }

    @Test
    void yaml12CoreTypeSamples() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    T:
                      type: object
                      properties:
                        a: {type: string, default: yes}
                        b: {type: string, default: off}
                        c: {type: string, default: on}
                        d: {type: boolean, default: true}
                        e: {type: boolean, default: false}
                        f: {type: integer, default: 3}
                        g: {type: number, default: 1.5}
                        h: {type: string, default: 2026-09-25}
                        i: {default: ~}
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        OpenApiNode properties = result.resolvedRoot().field("components").field("schemas")
                .field("T").field("properties");
        // YAML 1.2：yes/off/on 为字符串；true/false 布尔；数值/日期按核心规则
        assertThat(properties.field("a").field("default").kind()).isEqualTo(OpenApiNode.Kind.STRING);
        assertThat(properties.field("b").field("default").kind()).isEqualTo(OpenApiNode.Kind.STRING);
        assertThat(properties.field("c").field("default").kind()).isEqualTo(OpenApiNode.Kind.STRING);
        assertThat(properties.field("d").field("default").kind()).isEqualTo(OpenApiNode.Kind.BOOLEAN);
        assertThat(properties.field("e").field("default").kind()).isEqualTo(OpenApiNode.Kind.BOOLEAN);
        assertThat(properties.field("f").field("default").kind()).isEqualTo(OpenApiNode.Kind.NUMBER);
        assertThat(properties.field("g").field("default").kind()).isEqualTo(OpenApiNode.Kind.NUMBER);
        assertThat(properties.field("h").field("default").kind()).isEqualTo(OpenApiNode.Kind.STRING);
        assertThat(properties.field("i").field("default").kind()).isEqualTo(OpenApiNode.Kind.NULL);
    }

    // ---- CORE-UNKNOWN-01：上下文驱动的未知/扩展字段 ----

    @Test
    void rootAndPathsExtensionsIgnoredAndCountedNotIndexed() {
        String doc = "{\"openapi\":\"3.0.3\",\"paths\":{\"x-note\":{\"get\":{}}},"
                + "\"x-note/vendor\":{\"type\":\"sentinel\"}}";
        OpenApiParseResult result = TestDocuments.parse(doc);
        // 根扩展与 paths 扩展均忽略并计数，不进入解析视图
        assertThat(result.ignoredUnknownFields()).isEqualTo(2);
        assertThat(result.ignoredUnknownFieldNames()).contains("x-note/vendor", "x-note");
        assertThat(result.resolvedRoot().field("x-note/vendor")).isNull();
        // paths 扩展不产生 operation
        assertThat(result.index().operations()).isEqualTo(0);
    }

    @Test
    void schemaUserPropertyNamedLikeExtensionPreserved() {
        String doc = "{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{\"S\":{\"type\":\"object\","
                + "\"properties\":{\"x-note\":{\"type\":\"string\"}}}}}}";
        OpenApiParseResult result = TestDocuments.parse(doc);
        // 合法 schema 的用户属性名 x-note 必须保留，且不计为未知字段
        assertThat(result.resolvedRoot().field("components").field("schemas").field("S")
                .field("properties").field("x-note")).isNotNull();
        assertThat(result.ignoredUnknownFields()).isEqualTo(0);
    }

    // ---- CORE-UNKNOWN-02：components 非六类容器整体忽略并计数 ----

    @Test
    void componentsNonWhitelistedContainersIgnoredAndCountedNotResolved() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  examples:
                    Step:
                      value: sk-live-SENTINEL01
                  headers:
                    H:
                      schema:
                        type: string
                  schemas:
                    A:
                      type: string
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        OpenApiNode components = result.resolvedRoot().field("components");
        // 非六类容器（含固定词法段名）整体不进入解析视图
        assertThat(components.field("examples")).isNull();
        assertThat(components.field("headers")).isNull();
        // 六类合法容器与成员保持
        assertThat(components.field("schemas").field("A")).isNotNull();
        // 未知计数至少包含容器本身
        assertThat(result.ignoredUnknownFields()).isGreaterThanOrEqualTo(2);
        assertThat(result.ignoredUnknownFieldNames()).contains("examples", "headers");
        // 未知子树值不进入结果安全表示
        assertThat(String.valueOf(result)).doesNotContain("sk-live-SENTINEL01");
    }

    // ---- CORE-UNKNOWN-03：paths 扩展不消耗路径限额与文档计数 ----

    @Test
    void pathsExtensionsDoNotConsumeLimitOrCount() {
        // 200 个有效 path + 2 个扩展：扩展不消耗限额，paths() 只计有效条目
        StringBuilder sb = new StringBuilder("{\"openapi\":\"3.0.3\",\"paths\":{");
        for (int i = 0; i < 200; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\"/p").append(i).append("\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}");
        }
        sb.append(",\"x-note\":{\"get\":{}},\"x-future\":{}}}");
        OpenApiParseResult result = TestDocuments.parse(sb.toString());
        assertThat(result.paths()).isEqualTo(200);
        assertThat(result.index().operations()).isEqualTo(200);
        assertThat(result.ignoredUnknownFieldNames()).contains("x-note", "x-future");
    }

    @Test
    void pathsExtensionsOnlyCountsZeroAndNoOperations() {
        // 201 个仅扩展条目：不触发 PATHS_EXCEEDED（有效 path 数为 0），计数为 0
        StringBuilder sb = new StringBuilder("{\"openapi\":\"3.0.3\",\"paths\":{");
        for (int i = 0; i < 201; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\"x-e").append(i).append("\":{\"get\":{}}");
        }
        sb.append("}}");
        OpenApiParseResult result = TestDocuments.parse(sb.toString());
        assertThat(result.paths()).isEqualTo(0);
        assertThat(result.index().operations()).isEqualTo(0);
        assertThat(result.ignoredUnknownFields()).isEqualTo(201);
    }

    // ---- R4 CORE-UNKNOWN-03：paths 下非路径键不作为路径条目（视图/限额/索引同口径） ----

    @Test
    void nonPathKeysUnderPathsIgnoredNotCountedNotIndexed() {
        // vendor-note（任意非 x- 键）与 info（固定词）都不是以 / 开始的路径条目
        OpenApiParseResult vendor = TestDocuments.parse("""
                openapi: 3.0.3
                paths:
                  vendor-note:
                    get:
                      operationId: QA_ONLY
                """);
        assertThat(vendor.paths()).isEqualTo(0);
        assertThat(vendor.index().operations()).isEqualTo(0);
        assertThat(vendor.ignoredUnknownFields()).isEqualTo(1);
        assertThat(vendor.ignoredUnknownFieldNames()).containsExactly("vendor-note");

        OpenApiParseResult info = TestDocuments.parse("""
                openapi: 3.0.3
                paths:
                  info:
                    get: {}
                """);
        assertThat(info.paths()).isEqualTo(0);
        assertThat(info.index().operations()).isEqualTo(0);
        assertThat(info.ignoredUnknownFieldNames()).contains("info");
    }

    @Test
    void onlyNonPathKeysUnderPathsDoNotConsumeLimitAndCountZero() {
        // 201 个非路径键：不触发 PATHS_EXCEEDED（有效路径为 0），不产生 operation
        StringBuilder sb = new StringBuilder("{\"openapi\":\"3.0.3\",\"paths\":{");
        for (int i = 0; i < 201; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\"vendor").append(i).append("\":{\"get\":{}}");
        }
        sb.append("}}");
        OpenApiParseResult result = TestDocuments.parse(sb.toString());
        assertThat(result.paths()).isEqualTo(0);
        assertThat(result.index().operations()).isEqualTo(0);
        assertThat(result.ignoredUnknownFields()).isEqualTo(201);
    }

    @Test
    void slashPrefixedExtensionAndFixedWordPathsKept() {
        // 对照：以 / 开始的键是路径条目——/x-note、/info 都保留并计数
        String doc = """
                openapi: 3.0.3
                paths:
                  /x-note:
                    get:
                      responses: {'200': {description: ok}}
                  /info:
                    get:
                      responses: {'200': {description: ok}}
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        assertThat(result.paths()).isEqualTo(2);
        assertThat(result.index().operations()).isEqualTo(2);
        assertThat(result.ignoredUnknownFields()).isEqualTo(0);
    }

    // ---- R4 CORE-UNKNOWN-01：用户命名字典不因 x- 前缀删除合法键 ----

    @Test
    void extensionNamedLegalComponentDefinitionsPreservedInFiveContainers() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    x-QA: {type: string}
                  parameters:
                    x-QA: {name: q, in: query}
                  responses:
                    x-QA: {description: ok}
                  requestBodies:
                    x-QA: {content: {}}
                  securitySchemes:
                    x-QA: {type: http, scheme: bearer}
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        OpenApiNode components = result.resolvedRoot().field("components");
        assertThat(components.field("schemas").field("x-QA")).isNotNull();
        assertThat(components.field("parameters").field("x-QA")).isNotNull();
        assertThat(components.field("responses").field("x-QA")).isNotNull();
        assertThat(components.field("requestBodies").field("x-QA")).isNotNull();
        assertThat(components.field("securitySchemes").field("x-QA")).isNotNull();
        assertThat(result.ignoredUnknownFields()).isEqualTo(0);
        assertThat(result.schemas()).isEqualTo(1);
        assertThat(result.componentParameters()).isEqualTo(1);
    }

    @Test
    void securityRequirementAndDefinitionWithExtensionNamePreserved() {
        // 同名 security definition + requirement 均完整保留（核心结构，无端点）
        String doc = """
                openapi: 3.0.3
                paths: {}
                security:
                  - x-QA: []
                components:
                  securitySchemes:
                    x-QA: {type: http, scheme: bearer}
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        OpenApiNode requirement = result.resolvedRoot().field("security").items().get(0);
        assertThat(requirement.field("x-QA")).isNotNull();
        assertThat(result.resolvedRoot().field("components").field("securitySchemes")
                .field("x-QA")).isNotNull();
        assertThat(result.ignoredUnknownFields()).isEqualTo(0);
    }

    @Test
    void extensionNamedSchemaReferencedFromResponseResolves() {
        String doc = """
                openapi: 3.0.3
                paths:
                  /a:
                    get:
                      responses:
                        '200':
                          description: ok
                          content:
                            application/json:
                              schema:
                                $ref: '#/components/schemas/x-QA'
                components:
                  schemas:
                    x-QA: {type: string}
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        assertThat(result.schemas()).isEqualTo(1);
        assertThat(result.ignoredUnknownFields()).isEqualTo(0);
        assertThat(result.refCount()).isEqualTo(1);
    }

    @Test
    void extensionNamedSchemasStillRespectComponentLimit() {
        // 501 个合法 x-QA* 定义不能绕过既有 500 组件限额；500 边界保留
        StringBuilder over = new StringBuilder(
                "{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{");
        for (int i = 0; i < 501; i++) {
            if (i > 0) {
                over.append(',');
            }
            over.append("\"x-QA").append(i).append("\":{\"type\":\"string\"}");
        }
        over.append("}}}");
        assertThatThrownBy(() -> TestDocuments.parse(over.toString()))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_LIMIT_SCHEMAS_EXCEEDED));

        StringBuilder boundary = new StringBuilder(
                "{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{");
        for (int i = 0; i < 500; i++) {
            if (i > 0) {
                boundary.append(',');
            }
            boundary.append("\"x-QA").append(i).append("\":{\"type\":\"string\"}");
        }
        boundary.append("}}}");
        OpenApiParseResult ok = TestDocuments.parse(boundary.toString());
        assertThat(ok.schemas()).isEqualTo(500);
        assertThat(ok.ignoredUnknownFields()).isEqualTo(0);
    }

    @Test
    void extensionInsideComponentDefinitionStillIgnored() {
        // 组件对象内部真正扩展仍按既有规则忽略；components 根的非白名单 x-* 容器仍忽略
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  x-vendor:
                    nested: sentinel
                  schemas:
                    x-QA:
                      type: string
                      x-inner: 1
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        assertThat(result.resolvedRoot().field("components").field("x-vendor")).isNull();
        assertThat(result.resolvedRoot().field("components").field("schemas").field("x-QA"))
                .isNotNull();
        assertThat(result.ignoredUnknownFieldNames()).contains("x-vendor", "x-inner");
        assertThat(String.valueOf(result)).doesNotContain("sentinel");
    }
}
