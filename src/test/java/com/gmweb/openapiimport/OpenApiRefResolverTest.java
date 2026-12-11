package com.gmweb.openapiimport;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RefResolver 契约（D01 验收映射：六类白名单正例、N1/N19 远程 ref 与凭据脱敏、
 * N2 循环、N13/N14 白名单对照、N21c 本地未解析 ref、~0/~1 转义、共享引用非循环、
 * 解析次数与物化节点双预算）。
 */
class OpenApiRefResolverTest {

    private static final String CREDENTIAL_REF =
            "https://user:secret@attacker.example/expand.json?token=x#frag";

    private OpenApiRefResolver resolver() {
        return new OpenApiRefResolver(OpenApiParseLimits.defaults());
    }

    // ---- 六类白名单各有可通过引用样例 ----

    @Test
    void sixWhitelistTargetsEachResolvable() {
        String doc = """
                openapi: 3.0.3
                paths:
                  /a:
                    $ref: '#/paths/~1b'
                  /b:
                    get:
                      parameters:
                        - $ref: '#/components/parameters/P'
                      requestBody:
                        $ref: '#/components/requestBodies/B'
                      responses:
                        '200':
                          $ref: '#/components/responses/R'
                components:
                  parameters:
                    P:
                      name: p
                      in: query
                      schema:
                        $ref: '#/components/schemas/S'
                  requestBodies:
                    B:
                      content: {}
                  responses:
                    R:
                      description: ok
                  securitySchemes:
                    key:
                      $ref: '#/components/securitySchemes/base'
                    base:
                      type: apiKey
                      name: X-Key
                      in: header
                  schemas:
                    S:
                      type: string
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        // /a 经 #/paths/* 展开后与 /b 同规则计入（按使用位置计数）→ 2 个已识别 operation
        assertThat(result.index().operations()).isEqualTo(2);
        assertThat(result.index().getOperations()).isEqualTo(2);
        // 六类白名单目标各一次去重解析
        assertThat(result.refCount()).isEqualTo(6);
        assertThat(result.refBudgetUsed()).isGreaterThan(0);
    }

    @Test
    void sharedReferencesAreNotCycles() {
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
                                $ref: '#/components/schemas/S'
                  /b:
                    get:
                      responses:
                        '200':
                          description: ok
                          content:
                            application/json:
                              schema:
                                $ref: '#/components/schemas/S'
                components:
                  schemas:
                    S:
                      type: string
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        assertThat(result.index().operations()).isEqualTo(2);
    }

    @Test
    void tildeEscapesResolveAgainstLiteralKeys() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    "a~b":
                      type: string
                    "a/b":
                      type: string
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        OpenApiRefResolver resolver = resolver();
        assertThat(resolver.resolvePointer(result.resolvedRoot(), "#/components/schemas/a~0b")).isNotNull();
        assertThat(resolver.resolvePointer(result.resolvedRoot(), "#/components/schemas/a~1b")).isNotNull();
    }

    // ---- N1 / N19：远程 ref 拒绝与凭据脱敏 ----

    @Test
    void n1RemoteRefRejectedAndSanitized() {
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
                                $ref: "%s"
                """.formatted(CREDENTIAL_REF);
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    OpenApiDiagnostic d = e.diagnostic();
                    assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_REMOTE);
                    assertThat(d.refSanitized()).isEqualTo("https://attacker.example");
                    assertThat(d.refDigest()).isEqualTo(OpenApiDigests.sha256Hex(CREDENTIAL_REF));
                    // 原文要素零命中：userinfo/path/query/fragment 均不出现
                    assertThat(String.valueOf(d)).doesNotContain("user:secret", "expand.json", "token=x", "#frag");
                    assertThat(e.getMessage()).doesNotContain("user:secret", "expand.json", "token=x", "#frag");
                    assertThat(d.nodePath()).doesNotContain("/a").doesNotContain("$ref");
                });
    }

    @Test
    void n1ArbitrarySchemeAndFileAndRelativeRejected() {
        String remoteTemplate = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      $ref: 'gopher://x.example/y'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(remoteTemplate))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_REMOTE));
        String fileRef = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      $ref: 'file:///etc/passwd'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(fileRef))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_FILE_SCHEME));
        String relativeRef = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      $ref: './other.yaml#/components/schemas/B'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(relativeRef))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_EXTERNAL));
        String bareNameRef = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      $ref: 'common.yaml'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(bareNameRef))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_EXTERNAL));
    }

    // ---- N13 / N14：白名单目标对照 ----

    @Test
    void n14NonWhitelistedComponentTargetRejected() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  examples:
                    StepToken:
                      value: x
                  schemas:
                    A:
                      $ref: '#/components/examples/StepToken'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    OpenApiDiagnostic d = e.diagnostic();
                    assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN);
                    assertThat(d.refTargetClass()).isEqualTo("components.examples");
                    assertThat(d.refDigest()).isEqualTo(OpenApiDigests.sha256Hex("#/components/examples/StepToken"));
                    // 被拒指针原文与目标键原文零出现
                    assertThat(String.valueOf(d)).doesNotContain("StepToken");
                    assertThat(e.getMessage()).doesNotContain("StepToken", "#/components/examples");
                });
    }

    @Test
    void nonWhitelistedTopLevelPointerRejected() {
        // ref 位于已处理结构（components.schemas）内，指向非白名单前缀 → fail closed
        String doc = """
                openapi: 3.0.3
                paths: {}
                info:
                  contact: exists
                components:
                  schemas:
                    A:
                      $ref: '#/info/contact'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN);
                    assertThat(e.diagnostic().refTargetClass()).isEqualTo("other");
                });
    }

    // ---- N21c：本地未解析 ref 不含原始指针与敏感 path ----

    @Test
    void n21cUnresolvedLocalRefLeaksNoPointerOrSensitivePath() {
        String doc = """
                openapi: 3.0.3
                paths:
                  /tenants/secret-tenant/players:
                    get:
                      responses:
                        '200':
                          description: ok
                          content:
                            application/json:
                              schema:
                                $ref: '#/components/schemas/NoSuchType'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    OpenApiDiagnostic d = e.diagnostic();
                    assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_UNRESOLVED);
                    // 位置为序数 nodePath：paths[0].get.responses[0].content[0].schema
                    assertThat(d.nodePath())
                            .isEqualTo("paths[0].get.responses[0].content[0].schema");
                    assertThat(d.refDigest()).isEqualTo(OpenApiDigests.sha256Hex("#/components/schemas/NoSuchType"));
                    String text = String.valueOf(d) + e.getMessage();
                    assertThat(text).doesNotContain("secret-tenant", "NoSuchType", "#/components", "players");
                });
    }

    // ---- N2：引用循环 ----

    @Test
    void n2RefCycleRejectedWithOrdinalRing() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      $ref: '#/components/schemas/B'
                    B:
                      $ref: '#/components/schemas/A'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    OpenApiDiagnostic d = e.diagnostic();
                    assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_CYCLE);
                    assertThat(d.nodePath()).contains("components.schemas[");
                    assertThat(d.refDigest()).hasSize(64);
                    // schema 名 A/B 字面量与指针原文零出现
                    String text = String.valueOf(d) + e.getMessage();
                    assertThat(text).doesNotContain("#/components/schemas", "schemas.A", "'A'");
                });
    }

    @Test
    void sharedReferenceInMultipleLocationsNotFalseCycle() {
        // 同一目标多处合法引用不构成循环；真正的展开栈循环才拒绝
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    Node:
                      type: object
                      properties:
                        child:
                          $ref: '#/components/schemas/Leaf'
                    Leaf:
                      type: string
                """;
        TestDocuments.parse(doc); // 不抛出
    }

    // ---- 非法转义 ----

    @Test
    void badEscapeRejected() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      $ref: '#/components/schemas/a~2b'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_BAD_ESCAPE));
    }

    // ---- 预算 ----

    @Test
    void refResolutionBudgetExceeded() {
        // 60 个互不相同的指针各被引用一次，解析次数预算 10 → 第 11 次越界
        StringBuilder schemas = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            if (i > 0) {
                schemas.append(',');
            }
            schemas.append("\"T").append(i).append("\":{\"type\":\"string\"},\"S").append(i)
                    .append("\":{\"$ref\":\"#/components/schemas/T").append(i).append("\"}");
        }
        String doc = "{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{"
                + schemas + "}}}";
        OpenApiParseLimits small = OpenApiParseLimits.builder().refMaxResolutions(10).build();
        assertThatThrownBy(() -> TestDocuments.parse(doc, small))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED));
    }

    @Test
    void refMaterializedNodeBudgetExceeded() {
        // 15 个不同目标各含 10 个属性，逐一被引用 → 展开物化节点总数 > 100 的预算
        StringBuilder schemas = new StringBuilder();
        for (int i = 0; i < 15; i++) {
            if (i > 0) {
                schemas.append(',');
            }
            StringBuilder properties = new StringBuilder();
            for (int j = 0; j < 10; j++) {
                if (j > 0) {
                    properties.append(',');
                }
                properties.append("\"f").append(j).append("\":{\"type\":\"string\"}");
            }
            schemas.append("\"Big").append(i).append("\":{\"type\":\"object\",\"properties\":{")
                    .append(properties).append("}}");
        }
        StringBuilder user = new StringBuilder();
        for (int i = 0; i < 15; i++) {
            if (i > 0) {
                user.append(',');
            }
            user.append("\"Use").append(i).append("\":{\"$ref\":\"#/components/schemas/Big").append(i)
                    .append("\"}");
        }
        String doc = "{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{"
                + schemas + "," + user + "}}}";
        OpenApiParseLimits small = OpenApiParseLimits.builder().refMaxMaterializedNodes(100).build();
        assertThatThrownBy(() -> TestDocuments.parse(doc, small))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED));
    }

    @Test
    void cacheHitsDoNotConsumeResolutionBudget() {
        StringBuilder refs = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            if (i > 0) {
                refs.append(',');
            }
            refs.append("{\"$ref\":\"#/components/schemas/S\"}");
        }
        String doc = """
                {"openapi":"3.0.3","paths":{},"components":{"schemas":{
                  "S":{"type":"string"},
                  "List":{"type":"array","items":[%s]}
                }}}
                """.formatted(refs);
        // 500 处同指针引用：缓存命中不重复计解析次数，默认预算 10000 足够
        OpenApiParseResult result = TestDocuments.parse(doc);
        assertThat(result.refCount()).isEqualTo(1);
    }

    // ---- requestBodies / securitySchemes：仅解析引用与存在性 ----

    @Test
    void requestBodyRefResolvedForExistenceOnly() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.SINGLE_POST_JSON);
        assertThat(result.index().operations()).isEqualTo(1);
        assertThat(result.refCount()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void unresolvedRequestBodyRefRejected() {
        String doc = """
                openapi: 3.0.3
                paths:
                  /t:
                    post:
                      requestBody:
                        $ref: '#/components/requestBodies/Missing'
                      responses:
                        '201':
                          description: ok
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_UNRESOLVED));
    }

    // ---- CORE-BUDGET-01：缓存复用必须消耗展开成本 ----

    @Test
    void sharedRefDagBeyondLogicalBudgetRejected() {
        // 15 个 schema 的共享引用 DAG：无循环、原始深度低、约 1.7 KB；
        // 逻辑展开规模 16 万+ > 50000 —— 缓存命中不绕过展开预算
        assertThatThrownBy(() -> TestDocuments.parse(TestDocuments.sharedRefDagDoc(14)))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED));
    }

    @Test
    void sharedRefDagSmallAccepted() {
        // 对照：3 层同形共享引用合法成功，不误判循环
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.sharedRefDagDoc(3));
        assertThat(result.index().operations()).isEqualTo(0);
        assertThat(result.refCount()).isEqualTo(3); // S1/S2/S3 各一次唯一解析
    }

    @Test
    void cacheHitsStillConsumeExpansionBudget() {
        // 同一大目标被 15 处引用：解析次数去重（refCount=1），但每次复用仍按展开节点计费
        StringBuilder sites = new StringBuilder();
        for (int i = 0; i < 15; i++) {
            if (i > 0) {
                sites.append(',');
            }
            sites.append("\"Use").append(i).append("\":{\"$ref\":\"#/components/schemas/Big\"}");
        }
        StringBuilder properties = new StringBuilder();
        for (int j = 0; j < 10; j++) {
            if (j > 0) {
                properties.append(',');
            }
            properties.append("\"f").append(j).append("\":{\"type\":\"string\"}");
        }
        String doc = "{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{"
                + "\"Big\":{\"type\":\"object\",\"properties\":{" + properties + "}},"
                + sites + "}}}";
        // 物化 23 节点远低于 300，但 15 处复用 ×23=345 > 300 → 饱和计费拒绝
        OpenApiParseLimits tight = OpenApiParseLimits.builder().refMaxMaterializedNodes(300).build();
        assertThatThrownBy(() -> TestDocuments.parse(doc, tight))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED));
        // 对照：预算 400 足够 → 合法共享引用成功
        OpenApiParseResult ok = TestDocuments.parse(doc,
                OpenApiParseLimits.builder().refMaxMaterializedNodes(400).build());
        assertThat(ok.refCount()).isEqualTo(1);
    }

    // ---- CORE-REF-USE-01：引用用途与目标类别交叉错配 ----

    @Test
    void refUseMismatchMatrixRejected() {
        List<String> docs = List.of(
                // parameters 数组元素引用 schema（应为 parameters）
                """
                {"openapi":"3.0.3","paths":{"/a":{"get":{"parameters":[{"$ref":"#/components/schemas/S"}]}}},
                 "components":{"schemas":{"S":{"type":"string"}}}}
                """,
                // 响应位置引用参数（应为 responses）
                """
                {"openapi":"3.0.3","paths":{"/a":{"get":{"responses":{"200":{"$ref":"#/components/parameters/P"}}}}},
                 "components":{"parameters":{"P":{"name":"p","in":"query","schema":{"type":"string"}}}}}
                """,
                // 参数 schema 引用响应（应为 schemas）
                """
                {"openapi":"3.0.3","paths":{"/a":{"get":{"parameters":[{"schema":{"$ref":"#/components/responses/R"}}]}}},
                 "components":{"responses":{"R":{"description":"ok"}}}}
                """,
                // requestBody 引用 schema（应为 requestBodies）
                """
                {"openapi":"3.0.3","paths":{"/a":{"post":{"requestBody":{"$ref":"#/components/schemas/S"}}}},
                 "components":{"schemas":{"S":{"type":"string"}}}}
                """,
                // pathItem 引用 schema（应为 paths）
                """
                {"openapi":"3.0.3","paths":{"/a":{"$ref":"#/components/schemas/S"}},
                 "components":{"schemas":{"S":{"type":"string"}}}}
                """,
                // securityScheme 引用 schema（应为 securitySchemes）
                """
                {"openapi":"3.0.3","paths":{},"components":{"securitySchemes":{"key":{"$ref":"#/components/schemas/S"}},
                 "schemas":{"S":{"type":"string"}}}}
                """);
        for (String doc : docs) {
            assertThatThrownBy(() -> TestDocuments.parse(doc))
                    .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                            assertThat(e.diagnostic().code())
                                    .isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN));
        }
    }

    @Test
    void parameterRefToComponentParameterAccepted() {
        // 对照：与错误用途相同位置的合法用途（operation 级 parameters → components/parameters）
        String doc = """
                {"openapi":"3.0.3","paths":{"/a":{"get":{"parameters":[{"$ref":"#/components/parameters/P"}]}}},
                 "components":{"parameters":{"P":{"name":"page","in":"query","schema":{"type":"integer"}}}}}
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        assertThat(result.index().operations()).isEqualTo(1);
    }

    // ---- R4 REF-TARGET-01：已忽略子树不能经原始树引用重新成为有效结构 ----

    @Test
    void ignoredPathSubtreeReimportedViaRawRefRejected() {
        // paths.x-note 被正常视图过滤；/a 不得从原始树把扩展条目当 pathItem 重新展开
        String doc = """
                openapi: 3.0.3
                paths:
                  /a:
                    $ref: '#/paths/x-note'
                  x-note:
                    get: {}
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    OpenApiDiagnostic d = e.diagnostic();
                    assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN);
                    assertThat(d.refDigest()).isEqualTo(OpenApiDigests.sha256Hex("#/paths/x-note"));
                    // 位置用序数 nodePath、ref 用摘要：原始自由键零出现
                    String text = String.valueOf(d) + e.getMessage();
                    assertThat(text).doesNotContain("x-note");
                    assertThat(d.nodePath()).doesNotContain("/a");
                });
    }

    @Test
    void ignoredSchemaExtensionReimportedViaRawRefRejected() {
        // components.schemas.A.x-note 被当扩展忽略；B 不得引用它把扩展内容当 schema 展开
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      type: object
                      x-note: {type: string}
                    B:
                      $ref: '#/components/schemas/A/x-note'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    OpenApiDiagnostic d = e.diagnostic();
                    assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN);
                    assertThat(d.refDigest()).isEqualTo(OpenApiDigests.sha256Hex("#/components/schemas/A/x-note"));
                    String text = String.valueOf(d) + e.getMessage();
                    assertThat(text).doesNotContain("x-note");
                });
    }

    @Test
    void slashNamedPathTargetRemainsResolvable() {
        // 合法对照：#/paths/~1x-note 指向真正 /x-note 路径条目
        String doc = """
                openapi: 3.0.3
                paths:
                  /a:
                    $ref: '#/paths/~1x-note'
                  /x-note:
                    get: {}
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        assertThat(result.paths()).isEqualTo(2);
        assertThat(result.index().operations()).isEqualTo(2);
    }

    @Test
    void nestedExtensionNamedSchemaPropertyTargetRemainsResolvable() {
        // 合法对照：schema properties 下的用户属性 x-note 是合法嵌套目标
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      type: object
                      properties:
                        x-note: {type: string}
                    B:
                      $ref: '#/components/schemas/A/properties/x-note'
                """;
        OpenApiParseResult result = TestDocuments.parse(doc);
        OpenApiNode b = result.resolvedRoot().field("components").field("schemas").field("B");
        assertThat(b.field("type").scalarText()).isEqualTo("string");
    }

    @Test
    void resolvePointerAppliesSameTargetRoleChecksAsParse() {
        // 公开 resolvePointer 与 parse 的目标判断一致：对原始树直接解析跨 IGNORED 目标同样拒绝
        String raw = "{\"openapi\":\"3.0.3\",\"paths\":{\"x-note\":{\"get\":{}},\"/x-note\":{\"get\":{}}}}";
        OpenApiDocumentSource.RawInput input = OpenApiDocumentSource.fromBytes(
                raw.getBytes(java.nio.charset.StandardCharsets.UTF_8), OpenApiParseLimits.defaults());
        OpenApiNode root = new JsonTreeReader(OpenApiParseLimits.defaults()).read(input.content());
        assertThatThrownBy(() -> resolver().resolvePointer(root, "#/paths/x-note"))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    assertThat(e.diagnostic().code())
                            .isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN);
                    assertThat(String.valueOf(e.diagnostic()) + e.getMessage()).doesNotContain("x-note");
                });
        // 对照：同一原始树上的合法路径指针仍可解析
        assertThat(resolver().resolvePointer(root, "#/paths/~1x-note")).isNotNull();
    }

    // ---- R5 CORE-REF-TARGET-02：目标最终角色与引用用途一致（parse 与公开 resolvePointer 同一门禁） ----

    @Test
    void pathOperationTargetRejectedForPathItemUse() {
        // 反例 A：operation 目标不得被重新解释成 path item；未得到合法 path item 结构即拒绝
        String doc = """
                openapi: 3.0.3
                paths:
                  /a:
                    get:
                      responses:
                        '200':
                          description: ok
                  /b:
                    $ref: '#/paths/~1a/get'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    OpenApiDiagnostic d = e.diagnostic();
                    assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN);
                    assertThat(d.refDigest()).isEqualTo(OpenApiDigests.sha256Hex("#/paths/~1a/get"));
                    // 被拒指针原文零出现，位置为序数 nodePath
                    String text = String.valueOf(d) + e.getMessage();
                    assertThat(text).doesNotContain("#/paths/~1a/get").doesNotContain("/b");
                });
    }

    @Test
    void resolvePointerRejectsDeepPathTargetsAndAcceptsDirectPathItem() {
        // 同一原始树：operation/responses 子树与路径项 parameters 元素均不得冒充 path item；
        // 直接 path item 合法（卡内口径：#/paths/~1a/parameters/0 为路径项级参数元素）
        String raw = "{\"openapi\":\"3.0.3\",\"paths\":{\"/a\":{"
                + "\"parameters\":[{\"name\":\"p\",\"in\":\"query\"}],"
                + "\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}";
        OpenApiDocumentSource.RawInput input = OpenApiDocumentSource.fromBytes(
                raw.getBytes(java.nio.charset.StandardCharsets.UTF_8), OpenApiParseLimits.defaults());
        OpenApiNode root = new JsonTreeReader(OpenApiParseLimits.defaults()).read(input.content());
        for (String ref : List.of("#/paths/~1a/get", "#/paths/~1a/get/responses/200",
                "#/paths/~1a/parameters/0")) {
            assertThatThrownBy(() -> resolver().resolvePointer(root, ref))
                    .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                        assertThat(e.diagnostic().code()).as(ref)
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN);
                        assertThat(e.diagnostic().refDigest()).isEqualTo(OpenApiDigests.sha256Hex(ref));
                    });
        }
        assertThat(resolver().resolvePointer(root, "#/paths/~1a")).isNotNull();
    }

    @Test
    void schemaDictAndScalarTargetsRejectedForSchemaUse() {
        // 反例 B：SCHEMA_PROPERTIES 字典不得被当 schema（合法属性内容不得静默丢弃）
        String dictDoc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      type: object
                      properties:
                        x-note: {type: string}
                    B:
                      $ref: '#/components/schemas/A/properties'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(dictDoc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN));
        // 反例 C：标量目标 parse 拒绝；公开 resolvePointer 同规则拒绝（两入口一致）
        String scalarDoc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      type: string
                    B:
                      $ref: '#/components/schemas/A/type'
                """;
        assertThatThrownBy(() -> TestDocuments.parse(scalarDoc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN));
        // 合法对照：直接 schema 与合法嵌套属性（properties 成员）仍可解析
        String plain = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      type: object
                      properties:
                        x-note: {type: string}
                """;
        OpenApiParseResult result = TestDocuments.parse(plain);
        OpenApiRefResolver resolver = resolver();
        assertThatThrownBy(() -> resolver.resolvePointer(result.resolvedRoot(),
                "#/components/schemas/A/type"))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN));
        assertThat(resolver.resolvePointer(result.resolvedRoot(), "#/components/schemas/A")).isNotNull();
        assertThat(resolver.resolvePointer(result.resolvedRoot(),
                "#/components/schemas/A/properties/x-note")).isNotNull();
    }

    // ---- R6 CORE-REF-TARGET-02 残余：直接 paths 目标必须恰两段且第二段由 PATHS 策略认可 ----

    @Test
    void directPathArrayElementTargetRejectedBothEntries() {
        // V05 反例：/a 为非规范数组形状，/b 经 #/paths/~1a/0 借数组元素继承的
        // PATH_ITEM 角色获得准入；数组元素继承角色不等于指针为直接 path item
        String doc = "{\"openapi\":\"3.0.3\",\"paths\":{"
                + "\"/a\":[{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}],"
                + "\"/b\":{\"$ref\":\"#/paths/~1a/0\"}}}";
        assertThatThrownBy(() -> TestDocuments.parse(doc))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    OpenApiDiagnostic d = e.diagnostic();
                    assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN);
                    assertThat(d.refDigest()).isEqualTo(OpenApiDigests.sha256Hex("#/paths/~1a/0"));
                    String text = String.valueOf(d) + e.getMessage();
                    assertThat(text).doesNotContain("#/paths", "~1a");
                });
        // 公开 resolvePointer 共用同一门禁：深入导航（get/responses/200、parameters/0）
        // 不再获得准入；R5 口径不变——解码后恰两段
        String raw = "{\"openapi\":\"3.0.3\",\"paths\":{"
                + "\"/a\":[{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}],"
                + "\"/x-note\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}";
        OpenApiNode root = rawRoot(raw);
        OpenApiRefResolver resolver = resolver();
        for (String ref : List.of("#/paths/~1a/0", "#/paths/~1a/get",
                "#/paths/~1a/get/responses/200", "#/paths/~1a/parameters/0")) {
            assertThatThrownBy(() -> resolver.resolvePointer(root, ref))
                    .as(ref)
                    .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN);
                        assertThat(e.diagnostic().refDigest())
                                .isEqualTo(OpenApiDigests.sha256Hex(ref));
                    });
        }
        // 合法对照：真正 /x-note 直接对象 path item 保留（反例树中 /a 是数组，
        // 直接解析被对象形状门禁拒绝属正确行为，对象形状检查不放松）
        assertThat(resolver.resolvePointer(root, "#/paths/~1x-note")).isNotNull();
    }

    // ---- R6 CORE-REF-INDEX-01：数组下标有界解析，溢出沿缺失目标分支安全拒绝 ----

    @Test
    void arrayIndexOverflowSafelyUnresolvedBothEntries() {
        List<String> unresolvedRefs = List.of("#/components/schemas/A/enum/1",
                "#/components/schemas/A/enum/2147483647",
                "#/components/schemas/A/enum/2147483648",
                "#/components/schemas/A/enum/999999999999");
        // parse 现场：越界与溢出统一 OPENAPI_REF_UNRESOLVED，不抛原始 NumberFormatException
        for (String ref : unresolvedRefs) {
            String doc = "{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{"
                    + "\"A\":{\"type\":\"string\",\"enum\":[\"ok\"]},"
                    + "\"B\":{\"$ref\":\"" + ref + "\"}}}}";
            assertThatThrownBy(() -> TestDocuments.parse(doc))
                    .as("parse: " + ref)
                    .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                        OpenApiDiagnostic d = e.diagnostic();
                        assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_UNRESOLVED);
                        assertThat(d.refDigest()).isEqualTo(OpenApiDigests.sha256Hex(ref));
                        // 安全诊断：指针原文与输入下标零出现（安全码/序数位置/摘要/固定类别）
                        String text = String.valueOf(d) + e.getMessage();
                        assertThat(text).doesNotContain(ref.substring(1), "/A/");
                    });
        }
        // 同一 enum 夹具公开 resolvePointer 一致：索引 0 标量 → TARGET_FORBIDDEN；
        // 越界/溢出 → UNRESOLVED；摘要按真实 ref 计算，无引用现场时 line/nodePath 缺省
        String raw = "{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{"
                + "\"A\":{\"type\":\"string\",\"enum\":[\"ok\"]}}}}";
        OpenApiNode root = rawRoot(raw);
        OpenApiRefResolver resolver = resolver();
        assertThatThrownBy(() -> resolver.resolvePointer(root, "#/components/schemas/A/enum/0"))
                .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                        assertThat(e.diagnostic().code())
                                .isEqualTo(OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN));
        for (String ref : unresolvedRefs) {
            assertThatThrownBy(() -> resolver.resolvePointer(root, ref))
                    .as(ref)
                    .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                        OpenApiDiagnostic d = e.diagnostic();
                        assertThat(d.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_UNRESOLVED);
                        assertThat(d.refDigest()).isEqualTo(OpenApiDigests.sha256Hex(ref));
                        String text = String.valueOf(d) + e.getMessage();
                        assertThat(text).doesNotContain(ref.substring(1), "/A/");
                    });
        }
    }

    private OpenApiNode rawRoot(String raw) {
        OpenApiDocumentSource.RawInput input =
                TestDocuments.sourceOf(raw, OpenApiParseLimits.defaults());
        return new JsonTreeReader(OpenApiParseLimits.defaults()).read(input.content());
    }
}
