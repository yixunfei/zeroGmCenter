package com.gmweb.openapiimport;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.model.DataSource;
import com.gmweb.model.RemoteConnection;
import com.gmweb.model.Tenant;
import com.gmweb.model.User;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.PermissionRepository;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.repo.RolePermissionRepository;
import com.gmweb.repo.RoleRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.routing.DatasetBindingRepository;
import com.gmweb.routing.DatasetRepository;
import com.gmweb.service.SecretProvider;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * H03-OPENAPI-PARSE-INTEGRATION-D01 主 API/H2 集成：HTTP 正例、权限/租户、鉴权子集（N8）、
 * 脱敏（N1/N19/N21c）、文档级审计（N24）与零网络/零凭据协作者调用计数（N9 证据面）。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:openapiParseApi;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false"
})
@AutoConfigureMockMvc(print = org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint.NONE)
class OpenApiParseApiTest {

  private static final String PARSE_URI = "/api/data-platform/openapi/parse";
  private static final String SECRET_USERINFO = "user:secret";
  private static final String SENTINEL_ONE = "sk-live-SECRET123";
  private static final String SENTINEL_TWO = "sk-live-SECOND456";
  private static final String SENSITIVE_PATH = "/tenants/secret-tenant/players";

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired org.springframework.context.ApplicationContext applicationContext;
  @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users;
  @Autowired TenantRepository tenants;
  @Autowired DataSourceRepository sources;
  @Autowired RemoteConnectionRepository remotes;
  @Autowired AuditLogRepository audits;
  @Autowired RoleRepository roles;
  @Autowired RolePermissionRepository rolePermissions;
  @Autowired PermissionRepository permissions;
  @Autowired DatasetRepository datasets;
  @Autowired DatasetBindingRepository bindings;
  @MockBean DataAccessService dataAccess;
  @MockBean RemoteHttpClient remoteHttp;
  @MockBean SecretProvider secrets;

  private String admin;
  private String operator;
  private ListAppender<ILoggingEvent> logCapture;
  private long datasetsBefore;
  private long bindingsBefore;

  @BeforeEach
  void setup() throws Exception {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    admin = login("oa-admin-" + suffix, "ADMIN", 1L);
    operator = login("oa-operator-" + suffix, "OPERATOR", 1L);
    Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    logCapture = new ListAppender<>();
    logCapture.start();
    root.addAppender(logCapture);
    datasetsBefore = datasets.count();
    bindingsBefore = bindings.count();
  }

  @AfterEach
  void teardown() {
    ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logCapture);
    logCapture.list.clear();
    // 权限测试可能临时移除全局 ADMIN config:write 授权，恢复后断言
  }

  // ---- 正例：JSON/YAML、计数、文档级审计 ----

  @Test
  void parsesJsonDocumentWithCountsCandidatesAndDocumentLevelAudit() throws Exception {
    String document = """
        {
          "openapi": "3.0.3",
          "info": {"title": "T", "version": "1.0"},
          "servers": [{"url": "http://api.local:8080"}],
          "paths": {
            "/players": {"get": {"operationId": "listPlayers", "responses": {"200": {"description": "ok"}}}},
            "/teams": {"get": {"responses": {"200": {"description": "ok"}}}},
            "/matches": {"post": {"operationId": "createMatch", "responses": {"201": {"description": "ok"}}}}
          },
          "components": {"securitySchemes": {"key": {"type": "apiKey", "in": "header", "name": "X-Key"}}},
          "security": [{"key": []}]
        }
        """;
    String traceId = "trace-json-" + UUID.randomUUID();
    JsonNode data = parseOk(document, admin, null, traceId);

    assertThat(data.path("status").asText()).isEqualTo("PARSED");
    assertThat(data.path("documentSha256").asText()).hasSize(64);
    assertThat(data.path("documentBytes").asInt()).isEqualTo(document.getBytes(StandardCharsets.UTF_8).length);
    JsonNode summary = data.path("summary");
    assertThat(summary.path("openapiVersion").asText()).isEqualTo("3.0.3");
    assertThat(summary.path("paths").asInt()).isEqualTo(3);
    assertThat(summary.path("operations").asInt()).isEqualTo(3);
    assertThat(summary.path("getOperations").asInt()).isEqualTo(2);
    assertThat(summary.path("operationsWithOperationId").asInt()).isEqualTo(2);
    assertThat(summary.path("servers").get(0).asText()).isEqualTo("http://api.local:8080");
    JsonNode candidates = data.path("operations");
    assertThat(candidates).hasSize(2);
    assertThat(candidates.findValues("method").stream().map(JsonNode::asText).collect(Collectors.toList()))
        .containsExactlyInAnyOrder("GET", "GET");

    JsonNode audit = auditRow("OPENAPI_IMPORT_PARSED", traceId);
    JsonNode detail = json.readTree(audit.path("detail").asText());
    assertThat(detail.path("status").asText()).isEqualTo("PARSED");
    assertThat(detail.path("operations").asInt()).isEqualTo(3);
    assertThat(detail.path("getOperations").asInt()).isEqualTo(2);
    assertThat(detail.path("operationsWithOperationId").asInt()).isEqualTo(2);
    assertThat(detail.path("documentSha256").asText()).isEqualTo(data.path("documentSha256").asText());
    assertThat(detail.has("operationMethod")).isFalse();
    assertThat(detail.has("operationDigest")).isFalse();
    assertThat(detail.has("operationIdPresent")).isFalse();
    assertThat(audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .noneMatch(row -> row.getAction().equals("OPENAPI_IMPORT_REJECTED")
            && traceId.equals(row.getTraceId()))).isTrue();
    assertThat(datasets.count()).isEqualTo(datasetsBefore);
    assertThat(bindings.count()).isEqualTo(bindingsBefore);
    assertThat(logs()).doesNotContain("listPlayers").doesNotContain("/players").doesNotContain("/matches");
  }

  @Test
  void parsesP4YamlComponentReferenceDocument() throws Exception {
    String document = """
        openapi: 3.0.3
        info:
          title: Players
          version: "1.0"
        paths:
          /players:
            get:
              parameters:
                - $ref: '#/components/parameters/PageParam'
              responses:
                '200':
                  $ref: '#/components/responses/PlayerList'
        components:
          parameters:
            PageParam:
              name: page
              in: query
              required: true
              schema:
                type: integer
          responses:
            PlayerList:
              description: 分页玩家列表
              content:
                application/json:
                  schema:
                    $ref: '#/components/schemas/PlayerPage'
          schemas:
            PlayerPage:
              type: object
              required: [items, has_next]
              properties:
                items:
                  type: array
                  items:
                    $ref: '#/components/schemas/Player'
                has_next:
                  type: boolean
                page:
                  type: integer
            Player:
              type: object
              required: [id, name]
              properties:
                id:
                  type: integer
                name:
                  type: string
        """;
    JsonNode data = parseOk(document, admin, null, null);
    assertThat(data.path("status").asText()).isEqualTo("PARSED");
    assertThat(data.path("summary").path("refCount").asInt()).isEqualTo(4);
    assertThat(data.path("errors").isMissingNode()).isTrue();
  }

  @Test
  void emptyPathsAndPostOnlyDocumentsParseWithZeroGetCandidates() throws Exception {
    String empty = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"}, "paths": {}}
        """;
    JsonNode data = parseOk(empty, admin, null, null);
    JsonNode summary = data.path("summary");
    assertThat(summary.path("operations").asInt()).isZero();
    assertThat(summary.path("getOperations").asInt()).isZero();
    assertThat(summary.path("operationsWithOperationId").asInt()).isZero();
    assertThat(data.path("operations")).isEmpty();

    String postOnly = """
        {
          "openapi": "3.0.3", "info": {"title": "T", "version": "1"},
          "paths": {"/teams": {"post": {"operationId": "postTeams", "responses": {"201": {"description": "ok"}}}}}
        }
        """;
    JsonNode post = parseOk(postOnly, admin, null, null);
    JsonNode postSummary = post.path("summary");
    assertThat(postSummary.path("operations").asInt()).isEqualTo(1);
    assertThat(postSummary.path("getOperations").asInt()).isZero();
    assertThat(postSummary.path("operationsWithOperationId").asInt()).isEqualTo(1);
    assertThat(post.path("operations")).isEmpty();
  }

  // ---- 权限与租户 ----

  @Test
  void requiresAdminAndConfigWriteWithFrameworkSemantics() throws Exception {
    mvc.perform(multipartRequest("doc", validJson().getBytes(StandardCharsets.UTF_8), null))
        .andExpect(status().isUnauthorized());
    mvc.perform(multipartRequest("doc", validJson().getBytes(StandardCharsets.UTF_8), operator))
        .andExpect(status().isForbidden());
    long datasetsNow = datasets.count();
    withoutAdminConfigWrite(() -> {
      try {
        mvc.perform(multipartRequest("doc", validJson().getBytes(StandardCharsets.UTF_8), admin))
            .andExpect(status().isForbidden());
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    });
    mvc.perform(multipartRequest("doc", validJson().getBytes(StandardCharsets.UTF_8), admin))
        .andExpect(status().isOk());
    assertThat(datasets.count()).isEqualTo(datasetsNow);
  }

  @Test
  void rejectsForeignDisabledAndMismatchedDataSourcesSafely() throws Exception {
    long tenant2 = tenant2Id();
    String tenant2Admin = login("oa-admin2-" + UUID.randomUUID().toString().substring(0, 8), "ADMIN", tenant2);
    long enabledRemote = remote("oa-remote-a", "http://api.local:8080/v1", true, 1L);
    long disabledRemote = remote("oa-remote-b", "http://api.local:8080/v1", false, 1L);
    long foreignRemote = remote("oa-remote-c", "http://api.local:8080/v1", true, tenant2);
    long goodSource = httpSource("oa-src-good", enabledRemote, true, 1L);
    long disabledSource = httpSource("oa-src-disabled", enabledRemote, false, 1L);
    long wrongTypeSource = mysqlSource("oa-src-mysql", 1L);
    long missingRemoteSource = httpSource("oa-src-noremote", null, true, 1L);
    long crossRemoteSource = httpSource("oa-src-crossremote", foreignRemote, true, 1L);
    long disabledRemoteSource = httpSource("oa-src-disabledremote", disabledRemote, true, 1L);

    List<Long> rejectedForAdmin = List.of(goodSource + 999_999, disabledSource, wrongTypeSource,
        crossRemoteSource, disabledRemoteSource);
    for (long dataSourceId : rejectedForAdmin) {
      JsonNode error = parseRejected(validJson(), admin, dataSourceId, 400);
      assertThat(error.path("errors").get(0).path("code").asText()).isEqualTo("VALIDATION_ERROR");
    }
    // 跨租户数据源：租户 2 管理员不能读租户 1 的连接
    parseRejected(validJson(), tenant2Admin, goodSource, 400);
    // 合法指定可解析并返回真实关系快照
    JsonNode data = parseOk(validJson(), admin, goodSource, null);
    JsonNode snapshot = data.path("summary").path("dataSource");
    assertThat(snapshot.path("dataSourceId").asLong()).isEqualTo(goodSource);
    assertThat(snapshot.path("remoteConnectionId").asLong()).isEqualTo(enabledRemote);
    assertThat(snapshot.path("configVersion").asLong()).isZero();
    // settings.remoteConnectionId 为 null 时不需验证 RemoteConnection，属合法快照（卡未列为拒绝项）
    JsonNode noRemote = parseOk(validJson(), admin, missingRemoteSource, null);
    assertThat(noRemote.path("summary").path("dataSource").has("remoteConnectionId")).isFalse();

    assertThat(auditRows("OPENAPI_IMPORT_REJECTED")).isNotEmpty();
    assertThat(datasets.count()).isEqualTo(datasetsBefore);
    assertThat(bindings.count()).isEqualTo(bindingsBefore);
  }

  /** V01 FAILURE-01：已授权进入 service 的损坏所选配置 → 安全 400 + 恰一 REJECTED、无 PARSED。 */
  @Test
  void corruptSelectedDataSourceConfigIsSafeResourceRejectionWithOneRejectedAudit() throws Exception {
    DataSource source = new DataSource();
    source.setTenantId(1L);
    source.setName("oa-corrupt-" + UUID.randomUUID().toString().substring(0, 8));
    source.setSourceType("MANAGED");
    source.setDatabaseType(ConnectorType.HTTP_JSON.name());
    source.setEnabled(true);
    source.setConnectionOptions("{not-json");
    long corruptId = sources.save(source).getId();

    long rejectedBefore = rejectedCount();
    long parsedBefore = parsedCount();

    String traceId = "trace-corrupt-" + UUID.randomUUID();
    MockHttpServletRequestBuilder request = multipartRequest(
        "upload-" + UUID.randomUUID() + ".json", validJson().getBytes(StandardCharsets.UTF_8), admin)
        .param("dataSourceId", String.valueOf(corruptId))
        .header("X-Trace-Id", traceId);
    String body = mvc.perform(request).andExpect(status().isBadRequest()).andReturn().getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    lastResponse = body;
    JsonNode envelope = json.readTree(body);
    assertThat(envelope.path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    JsonNode fields = envelope.path("error").path("fields");
    assertThat(fields.path("status").asText()).isEqualTo("FAILED");
    assertThat(fields.path("errors").get(0).path("code").asText()).isEqualTo("VALIDATION_ERROR");
    assertThat(envelope.path("traceId").asText()).isEqualTo(traceId);
    // 资源拒绝不回显底层异常消息或配置原文
    assertThat(body).doesNotContain("连接配置损坏").doesNotContain("not-json");

    List<com.gmweb.model.AuditLog> rows = audits.findByTenantIdOrderByCreatedAtDesc(1L);
    assertThat(rows.stream().filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction())
        && traceId.equals(row.getTraceId())).count()).isEqualTo(1); // 恰一 REJECTED
    assertThat(parsedCount()).isEqualTo(parsedBefore); // 无 PARSED
    assertThat(rejectedCount()).isEqualTo(rejectedBefore + 1);
  }

  // ---- 建议（servers 匹配，租户隔离） ----

  @Test
  void suggestionsComeOnlyFromTenantEnabledHttpJsonSources() throws Exception {
    long tenant2 = tenant2Id();
    // 每个用例唯一 host，避免与其他用例遗留的租户内 HTTP_JSON 源产生合法匹配
    String host = "oa-sug-" + UUID.randomUUID().toString().substring(0, 8) + ".local";
    long matchedRemote = remote("oa-sug-remote", "http://" + host + ":8080/base", true, 1L);
    long matchedSource = httpSource("oa-sug-src", matchedRemote, true, 1L);
    long disabledRemote = remote("oa-sug-disabled", "http://" + host + ":8080/base", false, 1L);
    httpSource("oa-sug-disabledremote", disabledRemote, true, 1L);
    httpSource("oa-sug-disabledsrc", matchedRemote, false, 1L);
    mysqlSource("oa-sug-mysql", 1L);
    httpSource("oa-sug-foreign",
        remote("oa-sug-foreignremote", "http://" + host + ":8080/base", true, tenant2), true, 1L);

    String document = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "servers": [{"url": "http://%s:8080/base?token=leak"}],
         "paths": {}}
        """.formatted(host);
    JsonNode data = parseOk(document, admin, null, null);
    JsonNode suggestions = data.path("summary").path("suggestedDataSources");
    assertThat(suggestions).hasSize(1);
    assertThat(suggestions.get(0).path("dataSourceId").asLong()).isEqualTo(matchedSource);
    assertThat(suggestions.get(0).path("remoteConnectionId").asLong()).isEqualTo(matchedRemote);
    // server 只以 scheme+host:port 展示，query 泄漏面为零
    assertThat(data.path("summary").path("servers").get(0).asText())
        .isEqualTo("http://" + host + ":8080");
    assertThat(responseJson()).doesNotContain("token=leak");
    verifyNoInteractions(dataAccess, remoteHttp, secrets);
  }

  // ---- V01 SERVER-01：URL 清洗按 authority 隔离 ----

  @Test
  void serverUrlsWithSensitiveTailsStayWithinAuthority() throws Exception {
    // 纯单元断言：三反例尾部不再投影为主机；userinfo+端口与普通 path/query 对照保留
    assertThat(OpenApiEndpointSanitizer.endpoint("https://safe.example/private@REVIEW-PATH-SENTINEL"))
        .isEqualTo("https://safe.example");
    assertThat(OpenApiEndpointSanitizer.endpoint("https://safe.example?token=a@REVIEW-QUERY-SENTINEL"))
        .isEqualTo("https://safe.example");
    assertThat(OpenApiEndpointSanitizer.endpoint("https://safe.example#a@REVIEW-FRAGMENT-SENTINEL"))
        .isEqualTo("https://safe.example");
    assertThat(OpenApiEndpointSanitizer.endpoint("https://user:pass@safe.example:8443/path?q=x#f"))
        .isEqualTo("https://safe.example:8443");
    assertThat(OpenApiEndpointSanitizer.endpoint("https://safe.example/base/path?q=x#f"))
        .isEqualTo("https://safe.example");
    // 经完整端点 JSON：summary.servers 不携带任何尾部
    String document = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "servers": [{"url": "https://safe.example/private@REVIEW-PATH-SENTINEL"},
                     {"url": "https://safe.example?token=a@REVIEW-QUERY-SENTINEL"},
                     {"url": "https://safe.example#a@REVIEW-FRAGMENT-SENTINEL"}],
         "paths": {}}
        """;
    JsonNode data = parseOk(document, admin, null, null);
    JsonNode servers = data.path("summary").path("servers");
    // 端点集合去重：三条 URL 投影为同一 scheme://host:port
    assertThat(servers).hasSize(1);
    assertThat(servers.get(0).asText()).isEqualTo("https://safe.example");
    assertThat(responseJson()).doesNotContain("REVIEW-PATH-SENTINEL")
        .doesNotContain("REVIEW-QUERY-SENTINEL").doesNotContain("REVIEW-FRAGMENT-SENTINEL");
  }

  /** 修复前尾部被投影为伪主机造成建议误匹配；修复后以伪主机为 baseUrl 的连接不再匹配。 */
  @Test
  void projectedTailHostDoesNotPolluteSuggestionMatching() throws Exception {
    long attackerRemote = remote("oa-tail-remote", "https://review-path-sentinel", true, 1L);
    httpSource("oa-tail-src", attackerRemote, true, 1L);
    String document = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "servers": [{"url": "https://safe.example/private@REVIEW-PATH-SENTINEL"}],
         "paths": {}}
        """;
    JsonNode data = parseOk(document, admin, null, null);
    assertThat(data.path("summary").path("suggestedDataSources")).isEmpty();
  }

  // ---- N8：鉴权子集 ----

  @Test
  void unsupportedGlobalAuthSchemesFailTheDocumentSafely() throws Exception {
    List<String> schemeBlocks = List.of(
        "{\"basic\": {\"type\": \"http\", \"scheme\": \"basic\"}}",
        "{\"oauth\": {\"type\": \"oauth2\", \"flows\": {}}}",
        "{\"oid\": {\"type\": \"openIdConnect\"}}",
        "{\"mtls\": {\"type\": \"mutualTLS\"}}",
        "{\"weird\": {\"type\": 42}}",
        "{\"key\": {\"type\": \"apiKey\", \"in\": \"query\"}}");
    for (String scheme : schemeBlocks) {
      String document = """
          {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
           "paths": {"/players": {"get": {"responses": {"200": {"description": "ok"}}}}},
           "components": {"securitySchemes": %s},
           "security": [{"%s": []}]}
          """.formatted(scheme, schemeBlockKey(scheme));
      JsonNode error = parseRejected(document, admin, null, 400);
      assertThat(error.path("errors").get(0).path("code").asText()).isEqualTo("OPENAPI_AUTH_UNSUPPORTED");
      assertThat(error.path("errors").get(0).path("nodePath").asText()).isEqualTo("document.security[0]");
      assertThat(error.path("summary").isMissingNode()).isTrue();
      assertThat(error.path("operations").isMissingNode()).isTrue();
    }
    // 引用不存在的 scheme 同样安全拒绝
    String missing = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "paths": {"/players": {"get": {"responses": {"200": {"description": "ok"}}}}},
         "security": [{"ghost": []}]}
        """;
    assertThat(parseRejected(missing, admin, null, 400)
        .path("errors").get(0).path("code").asText()).isEqualTo("OPENAPI_AUTH_UNSUPPORTED");
  }

  @Test
  void operationLevelOverrideBlocksOnlyAffectedCandidate() throws Exception {
    String document = """
        {
          "openapi": "3.0.3", "info": {"title": "T", "version": "1"},
          "paths": {
            "/players": {"get": {"responses": {"200": {"description": "ok"}}}},
            "/restricted": {"get": {"security": [{"legacy": []}], "responses": {"200": {"description": "ok"}}}},
            "/open": {"get": {"security": [], "responses": {"200": {"description": "ok"}}}}
          },
          "components": {"securitySchemes": {
            "key": {"type": "apiKey", "in": "header", "name": "X-Key"},
            "legacy": {"type": "http", "scheme": "basic"}
          }},
          "security": [{"key": []}]
        }
        """;
    JsonNode data = parseOk(document, admin, null, null);
    JsonNode candidates = data.path("operations");
    assertThat(candidates).hasSize(3);
    JsonNode players = byOperationKey(candidates, "GET /players");
    assertThat(players.path("selectable").asBoolean()).isTrue();
    JsonNode restricted = byOperationKey(candidates, "GET /restricted");
    assertThat(restricted.path("selectable").asBoolean()).isFalse();
    assertThat(restricted.path("blockReasons").get(0).path("code").asText()).isEqualTo("OPENAPI_AUTH_UNSUPPORTED");
    assertThat(restricted.path("blockReasons").get(0).path("nodePath").asText())
        .isEqualTo("paths[1].get.security[0]");
    JsonNode open = byOperationKey(candidates, "GET /open");
    assertThat(open.path("selectable").asBoolean()).isTrue();
  }

  @Test
  void apiKeyAndBearerCandidatesAreSelectableWithoutLeakingUnknownSubtrees() throws Exception {
    String document = """
        {
          "openapi": "3.0.3", "info": {"title": "T", "version": "1"},
          "paths": {"/players": {"get": {"responses": {"200": {"description": "ok"}}}}},
          "components": {"securitySchemes": {
            "key": {"type": "apiKey", "in": "header", "name": "X-Key",
                    "description": "token %s", "example": "%s", "x-vendor-hint": "%s"},
            "bearer": {"type": "http", "scheme": "bearer", "x-note": "%s"}
          }},
          "security": [{"key": []}]
        }
        """.formatted(SENTINEL_ONE, SENTINEL_ONE, SENTINEL_TWO, SENTINEL_TWO);
    JsonNode data = parseOk(document, admin, null, null);
    JsonNode schemes = data.path("summary").path("securitySchemes");
    assertThat(schemes).hasSize(2);
    JsonNode key = schemes.get(0);
    assertThat(key.path("type").asText()).isEqualTo("apiKey");
    assertThat(key.path("in").asText()).isEqualTo("header");
    assertThat(key.path("name").asText()).isEqualTo("X-Key");
    assertThat(key.path("supported").asBoolean()).isTrue();
    String body = responseJson();
    assertThat(body).doesNotContain(SENTINEL_ONE).doesNotContain(SENTINEL_TWO);
    assertThat(logs()).doesNotContain(SENTINEL_ONE).doesNotContain(SENTINEL_TWO);
    assertThat(audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_PARSED".equals(row.getAction()))
        .map(com.gmweb.model.AuditLog::getDetail).collect(Collectors.joining()))
        .doesNotContain(SENTINEL_ONE).doesNotContain(SENTINEL_TWO);
    verifyNoInteractions(dataAccess, remoteHttp, secrets);
  }

  /** V01 AUTH-01：全局 security 要求值畸形 → 整文档 FAILED，诊断无原始 scheme 名/值。 */
  @Test
  void globalMalformedRequirementValueFailsDocumentWithoutRawNameOrValue() throws Exception {
    String document = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "paths": {"/players": {"get": {"responses": {"200": {"description": "ok"}}}}},
         "components": {"securitySchemes": {"secNAME-LEAK": {"type": "apiKey", "in": "header", "name": "X-Key"}}},
         "security": [{"secNAME-LEAK": null}]}
        """;
    JsonNode error = parseRejected(document, admin, null, 400);
    JsonNode diagnostic = error.path("errors").get(0);
    assertThat(diagnostic.path("code").asText()).isEqualTo("OPENAPI_SHAPE_INVALID");
    assertThat(diagnostic.path("nodePath").asText()).isEqualTo("document.security[0]");
    assertThat(diagnostic.path("keyDigest").asText()).isEqualTo(OpenApiDigests.sha256Hex("secNAME-LEAK"));
    assertThat(error.path("summary").isMissingNode()).isTrue();
    assertThat(error.path("operations").isMissingNode()).isTrue();
    assertThat(responseJson()).doesNotContain("secNAME-LEAK").doesNotContain("X-Key");
  }

  /** V01 AUTH-01：operation 级要求值畸形仅该候选不可选，其他 GET 保留可选。 */
  @Test
  void operationLevelMalformedRequirementValueBlocksOnlyAffectedCandidate() throws Exception {
    String document = """
        {
          "openapi": "3.0.3", "info": {"title": "T", "version": "1"},
          "paths": {
            "/players": {"get": {"responses": {"200": {"description": "ok"}}}},
            "/broken": {"get": {"security": [{"key": 123}], "responses": {"200": {"description": "ok"}}}}
          },
          "components": {"securitySchemes": {"key": {"type": "apiKey", "in": "header", "name": "X-Key"}}},
          "security": [{"key": []}]
        }
        """;
    JsonNode data = parseOk(document, admin, null, null);
    JsonNode candidates = data.path("operations");
    assertThat(candidates).hasSize(2);
    JsonNode players = byOperationKey(candidates, "GET /players");
    assertThat(players.path("selectable").asBoolean()).isTrue();
    JsonNode broken = byOperationKey(candidates, "GET /broken");
    assertThat(broken.path("selectable").asBoolean()).isFalse();
    assertThat(broken.path("blockReasons").get(0).path("code").asText()).isEqualTo("OPENAPI_SHAPE_INVALID");
    assertThat(broken.path("blockReasons").get(0).path("nodePath").asText())
        .isEqualTo("paths[1].get.security[0]");
  }

  /** V01 AUTH-01：apiKey name 缺失/空串在被引用处 fail closed（不再 200 可选）。 */
  @Test
  void apiKeySchemeWithoutNameIsRejectedAtReference() throws Exception {
    List<String> schemes = List.of(
        "{\"key\": {\"type\": \"apiKey\", \"in\": \"header\"}}",
        "{\"key\": {\"type\": \"apiKey\", \"in\": \"header\", \"name\": \"\"}}");
    for (String scheme : schemes) {
      String document = """
          {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
           "paths": {"/players": {"get": {"responses": {"200": {"description": "ok"}}}}},
           "components": {"securitySchemes": %s},
           "security": [{"key": []}]}
          """.formatted(scheme);
      JsonNode error = parseRejected(document, admin, null, 400);
      assertThat(error.path("errors").get(0).path("code").asText()).isEqualTo("OPENAPI_AUTH_UNSUPPORTED");
      assertThat(error.path("operations").isMissingNode()).isTrue();
    }
  }

  // ---- N1/N19：远程 ref 脱敏 ----

  @Test
  void remoteRefWithSensitiveUserInfoIsSanitizedEverywhere() throws Exception {
    String ref = "https://" + SECRET_USERINFO + "@attacker.example/expand.json?token=x#frag";
    String document = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "paths": {"/players": {"get": {"responses": {"200": {"description": "ok",
           "content": {"application/json": {"schema": {"$ref": "%s"}}}}}}}},
         "components": {"schemas": {}}}
        """.formatted(ref);
    JsonNode error = parseRejected(document, admin, null, 400);
    JsonNode diagnostic = error.path("errors").get(0);
    assertThat(diagnostic.path("code").asText()).isEqualTo("OPENAPI_REF_REMOTE");
    assertThat(diagnostic.path("refSanitized").asText()).isEqualTo("https://attacker.example");
    assertThat(diagnostic.path("refDigest").asText())
        .isEqualTo(OpenApiDigests.sha256Hex(ref));
    String body = responseJson();
    assertThat(body).doesNotContain(SECRET_USERINFO).doesNotContain("/expand.json")
        .doesNotContain("token=x").doesNotContain("#frag");
    assertThat(logs()).doesNotContain(SECRET_USERINFO).doesNotContain("/expand.json");
    assertThat(rejectedDetails()).doesNotContain(SECRET_USERINFO).doesNotContain("/expand.json")
        .doesNotContain("token=x").doesNotContain("#frag");
    verifyNoInteractions(dataAccess, remoteHttp, secrets);
  }

  // ---- N21c：敏感 path 下的本地 ref 脱敏 ----

  @Test
  void unresolvedLocalRefUnderSensitivePathIsSanitizedEverywhere() throws Exception {
    String pointer = "#/components/schemas/NoSuchType";
    String document = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "paths": {"%s": {"get": {"responses": {"200": {"description": "ok",
           "content": {"application/json": {"schema": {"$ref": "%s"}}}}}}}},
         "components": {"schemas": {}}}
        """.formatted(SENSITIVE_PATH, pointer);
    JsonNode error = parseRejected(document, admin, null, 400);
    JsonNode diagnostic = error.path("errors").get(0);
    assertThat(diagnostic.path("code").asText()).isEqualTo("OPENAPI_REF_UNRESOLVED");
    assertThat(diagnostic.path("nodePath").asText())
        .isEqualTo("paths[0].get.responses[0].content[0].schema");
    assertThat(diagnostic.path("refDigest").asText()).isEqualTo(OpenApiDigests.sha256Hex(pointer));
    String body = responseJson();
    assertThat(body).doesNotContain("secret-tenant").doesNotContain(pointer)
        .doesNotContain("paths./").doesNotContain("NoSuchType");
    assertThat(logs()).doesNotContain("secret-tenant").doesNotContain(pointer);
    assertThat(rejectedDetails()).doesNotContain("secret-tenant").doesNotContain(pointer);
  }

  // ---- N3：端点大小边界（配置限额先于解析） ----

  @Test
  void oversizeDocumentIsRejectedWithoutDigest() throws Exception {
    byte[] oversized = new byte[2 * 1024 * 1024 + 1];
    java.util.Arrays.fill(oversized, (byte) 'a');
    JsonNode error = parseRejected(new String(oversized, StandardCharsets.ISO_8859_1), admin, null, 400);
    JsonNode diagnostic = error.path("errors").get(0);
    assertThat(diagnostic.path("code").asText()).isEqualTo("OPENAPI_INPUT_TOO_LARGE");
    assertThat(diagnostic.path("limit").asInt()).isEqualTo(2 * 1024 * 1024);
    assertThat(error.path("documentSha256").isMissingNode()).isTrue();
    JsonNode audit = auditRow("OPENAPI_IMPORT_REJECTED", null);
    assertThat(audit.path("detail").asText()).doesNotContain("documentSha256");
  }

  @Test
  void emptyDocumentIsRejectedAsNotYaml() throws Exception {
    JsonNode error = parseRejected("", admin, null, 400);
    assertThat(error.path("errors").get(0).path("code").asText()).isEqualTo("OPENAPI_INPUT_NOT_YAML");
  }

  // ---- 审计事务证据：REQUIRES_NEW 在受控外层回滚后仍存活 ----

  @Test
  void rejectedAuditSurvivesControlledOuterRollback() {
    org.springframework.transaction.PlatformTransactionManager txManager =
        applicationContext.getBean(org.springframework.transaction.PlatformTransactionManager.class);
    OpenApiImportAudit importAudit = applicationContext.getBean(OpenApiImportAudit.class);
    com.gmweb.security.TenantContext.Snapshot snapshot = com.gmweb.security.TenantContext.snapshot();
    long before = audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction())).count();
    try {
      com.gmweb.security.TenantContext.set(1L); // 适配层前置条件：先设置有效租户
      new org.springframework.transaction.support.TransactionTemplate(txManager).execute(status -> {
        status.setRollbackOnly(); // 受控外层事务：提交前强制回滚
        importAudit.rejected("rollback-probe-actor", "deadbeefcafe", 7,
            List.of(OpenApiParseContract.OpenApiParseError.ofCode("OPENAPI_REF_REMOTE")), "parse");
        return null;
      });
    } finally {
      snapshot.restore(); // finally 恢复/清理
    }
    long after = audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction())).count();
    assertThat(after).isEqualTo(before + 1); // 外层回滚后失败记录仍在
    String detail = audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction())
            && row.getOperator().equals("rollback-probe-actor"))
        .findFirst().orElseThrow().getDetail();
    assertThat(detail).contains("deadbeefcafe").contains("OPENAPI_REF_REMOTE");
  }

  /** V01 TENANT-01：成功/失败两入口在缺租户上下文时拒绝且零写入（审计与指标均不落）。 */
  @Test
  void auditAdaptersRequireTenantContextAndWriteNothingWithoutIt() {
    OpenApiImportAudit importAudit = applicationContext.getBean(OpenApiImportAudit.class);
    com.gmweb.security.TenantContext.Snapshot snapshot = com.gmweb.security.TenantContext.snapshot();
    long tenant1Before = audits.findByTenantIdOrderByCreatedAtDesc(1L).size();
    try {
      com.gmweb.security.TenantContext.clear();
      var contract = new OpenApiParseContract.OpenApiParseSummary("3.0.3", 0, 0, 0, 0, 0, 0, 0, 0, 0,
          List.of(), List.of(), null, List.of());
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> importAudit.parsed("tenant-probe-actor", "cafe", 3, contract))
          .isInstanceOf(IllegalStateException.class);
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> importAudit.rejected("tenant-probe-actor", "cafe", 3,
                  List.of(OpenApiParseContract.OpenApiParseError.ofCode("VALIDATION_ERROR")), "parse"))
          .isInstanceOf(IllegalStateException.class);
      // 缺上下文零写入：租户 1 不落任何行（不继承 null→1 回退）
      assertThat(audits.findByTenantIdOrderByCreatedAtDesc(1L)).hasSize((int) tenant1Before);
    } finally {
      snapshot.restore();
    }
  }

  // ---- 辅助 ----

  private String validJson() {
    return """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "paths": {"/players": {"get": {"responses": {"200": {"description": "ok"}}}}}}
        """;
  }

  private JsonNode parseOk(String document, String token, Long dataSourceId, String traceId) throws Exception {
    MockHttpServletRequestBuilder request = multipartRequest(
        "upload-" + UUID.randomUUID() + ".json", document.getBytes(StandardCharsets.UTF_8), token);
    if (dataSourceId != null) {
      request.param("dataSourceId", String.valueOf(dataSourceId));
    }
    if (traceId != null) {
      request.header("X-Trace-Id", traceId);
    }
    String body = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    lastResponse = body;
    JsonNode envelope = json.readTree(body);
    if (traceId != null) {
      assertThat(envelope.path("traceId").asText()).isEqualTo(traceId);
    }
    JsonNode audit = auditRow("OPENAPI_IMPORT_PARSED", traceId);
    assertThat(audit.path("traceId").asText())
        .isEqualTo(traceId == null ? envelope.path("traceId").asText() : traceId);
    return envelope.path("data");
  }

  private JsonNode parseRejected(String document, String token, Long dataSourceId, int expectedStatus)
      throws Exception {
    MockHttpServletRequestBuilder request = multipartRequest(
        "upload-" + UUID.randomUUID() + ".json", document.getBytes(StandardCharsets.UTF_8), token);
    if (dataSourceId != null) {
      request.param("dataSourceId", String.valueOf(dataSourceId));
    }
    String body = mvc.perform(request).andExpect(status().is(expectedStatus)).andReturn().getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    lastResponse = body;
    JsonNode envelope = json.readTree(body);
    assertThat(envelope.path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    return envelope.path("error").path("fields");
  }

  private MockHttpServletRequestBuilder multipartRequest(String filename, byte[] bytes, String token) {
    MockHttpServletRequestBuilder request = MockMvcRequestBuilders.multipart(PARSE_URI)
        .file(new MockMultipartFile("document", filename, "application/json", bytes));
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    return request;
  }

  private String responseJson() {
    return lastResponse == null ? "" : lastResponse;
  }

  private String lastResponse;

  private String logs() {
    return logCapture.list.stream().map(ILoggingEvent::getFormattedMessage)
        .collect(Collectors.joining("\n"));
  }

  private String rejectedDetails() {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction()))
        .map(com.gmweb.model.AuditLog::getDetail)
        .collect(Collectors.joining("\n"));
  }

  private long rejectedCount() {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction())).count();
  }

  private long parsedCount() {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_PARSED".equals(row.getAction())).count();
  }

  private JsonNode auditRow(String action, String traceId) throws Exception {
    return auditRows(action).stream()
        .filter(row -> traceId == null || traceId.equals(row.path("traceId").asText()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing audit row " + action));
  }

  private List<JsonNode> auditRows(String action) throws Exception {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> action.equals(row.getAction()))
        .map(row -> (JsonNode) json.valueToTree(Map.of(
            "detail", row.getDetail() == null ? "" : row.getDetail(),
            "traceId", row.getTraceId() == null ? "" : row.getTraceId())))
        .toList();
  }

  private JsonNode byOperationKey(JsonNode candidates, String key) {
    for (JsonNode candidate : candidates) {
      if (key.equals(candidate.path("operationKey").asText())) {
        return candidate;
      }
    }
    throw new AssertionError("missing candidate " + key);
  }

  private String schemeBlockKey(String scheme) {
    int start = scheme.indexOf('"') + 1;
    return scheme.substring(start, scheme.indexOf('"', start));
  }

  private void withoutAdminConfigWrite(Runnable action) {
    var adminRole = roles.findByRoleKeyAndTenantIdIsNull("ADMIN").orElseThrow();
    var permission = permissions.findByPermissionKeyAndEnabledTrue("config:write").orElseThrow();
    List<com.gmweb.model.RolePermission> removed = rolePermissions.findByRoleId(adminRole.getId()).stream()
        .filter(link -> link.getPermissionId().equals(permission.getId()))
        .toList();
    rolePermissions.deleteAll(removed);
    try {
      action.run();
    } finally {
      rolePermissions.saveAll(removed);
    }
  }

  private long tenant2Id() {
    Tenant tenant = new Tenant();
    tenant.setTenantKey("oa-other-" + UUID.randomUUID().toString().substring(0, 8));
    tenant.setName("Other tenant");
    return tenants.save(tenant).getId();
  }

  private String login(String name, String role, long tenantId) throws Exception {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("openapi-test-password"));
    user.setRole(role);
    user.setTenantId(tenantId);
    user.setEnabled(true);
    users.save(user);
    String body = mvc.perform(MockMvcRequestBuilders.post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("username", name, "password", "openapi-test-password"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data").path("token").asText();
  }

  private long remote(String name, String baseUrl, boolean enabled, long tenantId) {
    RemoteConnection remote = new RemoteConnection();
    remote.setName(name + "-" + UUID.randomUUID().toString().substring(0, 8));
    remote.setTenantId(tenantId);
    remote.setBaseUrl(baseUrl);
    remote.setEnabled(enabled);
    return remotes.save(remote).getId();
  }

  private long httpSource(String name, Long remoteId, boolean enabled, long tenantId) throws Exception {
    DataSource source = new DataSource();
    source.setTenantId(tenantId);
    source.setName(name + "-" + UUID.randomUUID().toString().substring(0, 8));
    source.setSourceType("MANAGED");
    source.setDatabaseType(ConnectorType.HTTP_JSON.name());
    source.setEnabled(enabled);
    source.setConnectionOptions(json.writeValueAsString(new ConnectionSettings(
        ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, remoteId, 5)));
    return sources.save(source).getId();
  }

  private long mysqlSource(String name, long tenantId) throws Exception {
    DataSource source = new DataSource();
    source.setTenantId(tenantId);
    source.setName(name + "-" + UUID.randomUUID().toString().substring(0, 8));
    source.setSourceType("MANAGED");
    source.setDatabaseType(ConnectorType.MYSQL.name());
    source.setEnabled(true);
    source.setEncryptedPassword("fixture");
    source.setConnectionOptions(json.writeValueAsString(new ConnectionSettings(
        ConnectorType.MYSQL, "localhost", 3306, "game", "reader", "", true, false, null, 10)));
    return sources.save(source).getId();
  }
}
