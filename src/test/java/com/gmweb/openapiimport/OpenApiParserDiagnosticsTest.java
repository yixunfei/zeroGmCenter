package com.gmweb.openapiimport;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 安全诊断载体与核心边界（D01 验收映射：N1/N19 sentinel 零命中、N21c、
 * 诊断可独立序列化验证、无 IO 协作者的结构审查、恶意 URL 夹具实际解析、
 * 安全结果/异常消息不携带文档文本）。
 * 说明：本片不测真实 DNS/网络（无法在本环境诚实声称实测 DNS 零次），
 * 以"构造器无 IO 类型 + 恶意 URL 夹具解析行为 + 异常消息审查"证明核心边界。
 */
class OpenApiParserDiagnosticsTest {

    private static final String SENTINEL_USERINFO = "user:secret";
    private static final String SENTINEL_TOKEN = "token=x";
    private static final String CREDENTIAL_REF =
            "https://user:secret@attacker.example/expand.json?token=x#frag";

    @Test
    void diagnosticSerializesOnlySafeFields() throws Exception {
        OpenApiDiagnostic diagnostic = OpenApiDiagnostic.ref(
                OpenApiErrorCode.OPENAPI_REF_REMOTE, 7, "paths[0].get.responses[0].content[0].schema",
                "https://attacker.example", OpenApiDigests.sha256Hex(CREDENTIAL_REF), "other");
        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(diagnostic);
        assertThat(json).contains("OPENAPI_REF_REMOTE");
        assertThat(json).contains("https://attacker.example");
        assertThat(json).doesNotContain(SENTINEL_USERINFO, SENTINEL_TOKEN, "expand.json", "#frag");
        // 可从 JSON 独立读回
        OpenApiDiagnostic roundTrip = mapper.readValue(json, OpenApiDiagnostic.class);
        assertThat(roundTrip.code()).isEqualTo(OpenApiErrorCode.OPENAPI_REF_REMOTE);
        assertThat(roundTrip.refSanitized()).isEqualTo("https://attacker.example");
    }

    @Test
    void allMalformedFixturesProduceMessagesWithoutDocumentText() {
        List<String> fixtures = List.of(
                "not json at all",
                "{\"openapi\":\"3.0.3\",\"paths\":{},\"x-deep\":"
                        + "{\"a\":".repeat(70) + "1" + "}".repeat(70) + "}",
                "{\"openapi\":\"2.0\",\"paths\":{}}",
                "{\"openapi\":\"3.0.3\"}",
                "{invalid json",
                "openapi: 3.0.3\npaths: {}\n---\nopenapi: 3.0.3\n");
        for (String fixture : fixtures) {
            try {
                TestDocuments.parse(fixture);
            } catch (OpenApiParseException e) {
                String message = e.getMessage();
                assertThat(message).startsWith("OPENAPI_");
                assertThat(message).doesNotContain("not json at all", "invalid", "{\\\"openapi\\\"");
                // 消息不携带文档原文片段：只允许 code、行号与序数 nodePath
                assertThat(message).matches("OPENAPI_[A-Z_]+( \\(line \\d+\\))?( at [A-Za-z0-9_\\[\\](). ]+)?");
            }
        }
    }

    @Test
    void credentialSentinelNeverAppearsInResultOrException() {
        String doc = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      $ref: "%s"
                """.formatted(CREDENTIAL_REF);
        try {
            TestDocuments.parse(doc);
            throw new AssertionError("expected OPENAPI_REF_REMOTE");
        } catch (OpenApiParseException e) {
            String combined = String.valueOf(e.diagnostic()) + " " + e.getMessage();
            assertThat(combined).doesNotContain(SENTINEL_USERINFO, SENTINEL_TOKEN, "expand.json", "#frag");
            assertThat(e.diagnostic().refSanitized()).isEqualTo("https://attacker.example");
        }
    }

    @Test
    void sanitizeRemoteStripsEverythingButSchemeHostPort() {
        assertThat(OpenApiRefResolver.sanitizeRemote("https://h1.example:8443/p?q=1#f"))
                .isEqualTo("https://h1.example:8443");
        assertThat(OpenApiRefResolver.sanitizeRemote("http://u:p@host.example/path"))
                .isEqualTo("http://host.example");
        assertThat(OpenApiRefResolver.sanitizeRemote("https://[fd00::1]:8080/x")).isNull();
        assertThat(OpenApiRefResolver.sanitizeRemote("https://host.example/path?x=$SECRET")).isEqualTo("https://host.example");
    }

    @Test
    void parserAndResolverConstructorsAcceptNoIoCollaborators() {
        assertNoIoParameters(OpenApiDocumentParser.class);
        assertNoIoParameters(OpenApiRefResolver.class);
    }

    private void assertNoIoParameters(Class<?> type) {
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            for (Class<?> parameter : constructor.getParameterTypes()) {
                String name = parameter.getName();
                assertThat(name).doesNotContain("HttpClient", "java.io", "java.nio.file",
                        "java.net", "Sql", "DataSource", "RestTemplate", "WebClient", "Credential");
            }
        }
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().startsWith("parse") || method.getName().startsWith("resolve")) {
                for (Class<?> parameter : method.getParameterTypes()) {
                    String name = parameter.getName();
                    assertThat(name).doesNotContain("HttpClient", "java.nio.file",
                            "Sql", "DataSource", "RestTemplate", "WebClient", "Credential");
                }
            }
        }
    }

    @Test
    void maliciousUrlFixtureParsesInMemoryAndFailsClosed() {
        // 恶意 URL 变体逐一实际解析：全部在内存内被分类拒绝，不产生任何成功结果
        List<String> malicious = List.of(
                "http://169.254.169.254/latest/meta-data",
                "https://user:secret@attacker.example/expand.json?token=x#frag",
                "file:///etc/passwd",
                "gopher://x.example:70/y",
                "ldap://attacker.example/dc=x");
        for (String ref : malicious) {
            String doc = """
                    openapi: 3.0.3
                    paths: {}
                    components:
                      schemas:
                        A:
                          $ref: '%s'
                    """.formatted(ref.replace("'", "''"));
            assertThatThrownBy(() -> TestDocuments.parse(doc))
                    .isInstanceOfSatisfying(OpenApiParseException.class, e ->
                            assertThat(e.diagnostic().code()).isIn(
                                    OpenApiErrorCode.OPENAPI_REF_REMOTE,
                                    OpenApiErrorCode.OPENAPI_REF_FILE_SCHEME,
                                    OpenApiErrorCode.OPENAPI_REF_EXTERNAL));
        }
    }

    @Test
    void indexAndResultToStringCarryNoOperationText() {
        OpenApiParseResult result = TestDocuments.parse(TestDocuments.MULTI_GET_JSON);
        assertThat(result.index().toString()).doesNotContain("/players", "/teams", "listPlayers");
        assertThat(result.toString()).doesNotContain("/players", "/teams", "listPlayers");
        // operationDigest/documentSha256 语义分离：结果不提供任何 operation 摘要字段
        assertThat(result.index().entries()).allSatisfy(entry ->
                assertThat(entry.operationKey()).doesNotContain("secret"));
    }

    @Test
    void diagnosticExceptionForEarlyFailureCarriesNoOperationSummary() {
        // 早期失败（版本不支持）的诊断不含任何 operation 摘要（N24 早期失败缺省口径的核心侧）
        assertThatThrownBy(() -> TestDocuments.parse("{\"openapi\":\"2.0\",\"paths\":{}}"))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    assertThat(e.diagnostic().code()).isEqualTo(OpenApiErrorCode.OPENAPI_VERSION_UNSUPPORTED);
                    assertThat(e.getMessage()).doesNotContain("operation", "GET", "digest");
                });
    }

    @Test
    void expansionBudgetRejectionDiagnosticIsSafe() {
        // 展开预算拒绝的诊断同样只含 code/line/序数 nodePath，schema 名与指针原文零出现
        assertThatThrownBy(() -> TestDocuments.parse(TestDocuments.sharedRefDagDoc(14)))
                .isInstanceOfSatisfying(OpenApiParseException.class, e -> {
                    assertThat(e.diagnostic().code())
                            .isEqualTo(OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED);
                    assertThat(e.getMessage())
                            .matches("OPENAPI_[A-Z_]+( \\(line \\d+\\))?( at [A-Za-z0-9_\\[\\](). ]+)?");
                    assertThat(e.getMessage()).doesNotContain("S13", "#/components", "sentinel");
                });
    }
}
