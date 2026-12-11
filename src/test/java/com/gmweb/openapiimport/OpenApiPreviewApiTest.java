package com.gmweb.openapiimport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.model.User;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.repo.UserRepository;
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

/**
 * H03-OPENAPI-PREVIEW-MAPPING-D01 主 API/H2 集成：正例（确定性候选 + MAPPING_PENDING /
 * REGISTERED_CAPABLE / 重复请求稳定）、operation 选择反例（NOT_FOUND/MISMATCH/PATH_PARAM_
 * MISSING/非 GET/NOT_SELECTED）、映射 fail-closed 反例（oneOf/required+nullable/数组对象/
 * 动态 keys/递归/超限/format）、缺口面（无 items/hasNext、缺预算、互斥槽位、伪造 physical、
 * 重复/非法 logical）、N21b 敏感原文零泄漏、恰一 REJECTED 审计、缺租户零审计、零网络
 * （网络协作者 MockBean 零交互，与 parse D02 同口径）。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:openapiPreviewApi;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false"
})
@AutoConfigureMockMvc(print = org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint.NONE)
class OpenApiPreviewApiTest {

  private static final String PREVIEW_URI = "/api/data-platform/openapi/preview";
  private static final String SENSITIVE_PATH = "/tenants/secret-tenant/players";
  private static final String SENSITIVE_OPERATION_ID = "sk-live-OPID999";

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users;
  @Autowired AuditLogRepository audits;
  @MockBean DataAccessService dataAccess;
  @MockBean RemoteHttpClient remoteHttp;
  @MockBean SecretProvider secrets;

  private String admin;
  private String operator;
  private ListAppender<ILoggingEvent> logCapture;

  @BeforeEach
  void setup() throws Exception {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    admin = login("oa-pv-admin-" + suffix, "ADMIN");
    operator = login("oa-pv-operator-" + suffix, "OPERATOR");
    Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    logCapture = new ListAppender<>();
    logCapture.start();
    root.addAppender(logCapture);
  }

  @AfterEach
  void teardown() {
    ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logCapture);
    logCapture.list.clear();
  }

  // ---- 正例 ----

  @Test
  void previewProducesDeterministicCandidatesAndMappingPending() throws Exception {
    long rejectedBefore = rejectedCount();
    String traceId = "trace-pv-" + UUID.randomUUID();
    JsonNode data = previewOk(baseDocument(), admin, traceId, params("GET /players"));

    assertThat(data.path("status").asText()).isEqualTo("MAPPING_PENDING");
    assertThat(data.path("documentSha256").asText()).hasSize(64);
    assertThat(data.path("errors").isMissingNode()).isTrue();
    JsonNode operation = data.path("operation");
    assertThat(operation.path("operationMethod").asText()).isEqualTo("GET");
    assertThat(operation.path("operationDigest").asText()).isEqualTo(sha256Hex("GET /players"));
    assertThat(operation.path("operationIdPresent").asBoolean()).isTrue();
    assertThat(data.has("operationKey")).isFalse();
    assertThat(data.has("operationId")).isFalse();

    // H03-OPENAPI-PREVIEW-ROWS-01：候选来自 items 元素 object 行 schema（行字段），
    // 外壳字段（items/has_next/page/next_cursor）不进入映射候选
    JsonNode candidates = data.path("mappingCandidates");
    assertThat(candidates).hasSize(7);
    assertThat(field(candidates, "id").path("valueType").asText()).isEqualTo("INTEGER");
    assertThat(field(candidates, "id").path("nullable").asBoolean()).isFalse();
    assertThat(field(candidates, "name").path("valueType").asText()).isEqualTo("STRING");
    assertThat(field(candidates, "created_at").path("valueType").asText()).isEqualTo("DATETIME");
    assertThat(field(candidates, "note").path("nullable").asBoolean()).isTrue();
    JsonNode flag = field(candidates, "flag");
    assertThat(flag.path("enumValues").get(0).asText()).isEqualTo("on");
    assertThat(flag.path("enumValueCount").asInt()).isEqualTo(2);
    // 行内 object 整体 OBJECT 不展开；行内标量数组 ARRAY
    assertThat(field(candidates, "profile").path("valueType").asText()).isEqualTo("OBJECT");
    assertThat(field(candidates, "tags").path("valueType").asText()).isEqualTo("ARRAY");
    assertThat(candidates.toString()).doesNotContain("has_next").doesNotContain("next_cursor")
        .doesNotContain("\"items\"");

    // 分页建议仍来自响应根（外壳字段），含 P4 参数建议
    JsonNode hints = data.path("paginationHints");
    assertThat(fieldKinds(hints, "items")).containsExactly("items");
    assertThat(fieldKinds(hints, "has_next")).containsExactly("hasNext");
    assertThat(fieldKinds(hints, "next_cursor")).containsExactly("cursor", "pageEcho", "offsetEcho");
    assertThat(fieldKinds(hints, "page")).isEmpty();
    List<String> params = new java.util.ArrayList<>();
    hints.path("paramCandidates").forEach(p -> params.add(p.path("name").asText()));
    assertThat(params).contains("page", "pageSize", "cursor");

    List<String> missingKinds = missingKinds(data);
    assertThat(missingKinds).contains("MAPPING", "PAGINATION_SLOT");

    // 成功响应零审计；网络协作者零交互（零网络/零 metadata/零凭据）
    assertThat(rejectedCount()).isEqualTo(rejectedBefore);
    verifyNoInteractions(dataAccess, remoteHttp, secrets);
  }

  @Test
  void repeatedRequestsProduceStableDigestAndCandidates() throws Exception {
    JsonNode first = previewOk(baseDocument(), admin, null, params("GET /players"));
    JsonNode second = previewOk(baseDocument(), admin, null, params("GET /players"));
    assertThat(first.path("documentSha256").asText())
        .isEqualTo(second.path("documentSha256").asText());
    assertThat(first.path("mappingCandidates").toString())
        .isEqualTo(second.path("mappingCandidates").toString());
    assertThat(first.path("paginationHints").toString())
        .isEqualTo(second.path("paginationHints").toString());
  }

  @Test
  void confirmedPageSlotAndBudgetsReturnRegisteredCapable() throws Exception {
    JsonNode data = previewOk(baseDocument(), admin, null, withSelection(params("GET /players"),
        selections("PAGED", """
            {"itemsField":"items","hasNextField":"has_next","pageParam":"page",
             "pageSizeParam":"page_size","pageSize":10,"maxRequests":100,"maxRows":1000,
             "maxBytes":1048576,"maxDurationMs":60000}""")));
    assertThat(data.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");
    assertThat(data.path("missing")).isEmpty();
    verifyNoInteractions(dataAccess, remoteHttp, secrets);
  }

  @Test
  void confirmedCursorSlotRequiresCursorParamAndNextCursorField() throws Exception {
    JsonNode data = previewOk(baseDocument(), admin, null, withSelection(params("GET /players"),
        selections("CURSOR", """
            {"itemsField":"items","hasNextField":"has_next","nextCursorField":"next_cursor",
             "cursorParam":"cursor","pageSize":10,"maxRequests":100,"maxRows":1000,
             "maxBytes":1048576,"maxDurationMs":60000}""")));
    assertThat(data.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");
  }

  // ---- H03-OPENAPI-PREVIEW-ROWS-01：响应根与行 schema 分离 ----

  @Test
  void envelopeScalarArrayIsNotARowMappingAndKeepsGap() throws Exception {
    // 标量数组外壳（V01 反例）：无行数组 → 零候选 + MAPPING 缺口；外壳字段不得充作行映射
    String document = docWithRowSchema("{\"type\":\"integer\"}");
    JsonNode data = previewOk(document, admin, null, withSelection(params("GET /players"),
        "{\"mappings\":[],\"paginationSlot\":\"PAGED\",\"paginationForm\":"
            + "{\"itemsField\":\"items\",\"hasNextField\":\"has_next\",\"pageParam\":\"page\","
            + "\"pageSizeParam\":\"page_size\",\"pageSize\":10,\"maxRequests\":100,"
            + "\"maxRows\":1000,\"maxBytes\":1048576,\"maxDurationMs\":60000}}"));
    assertThat(data.path("status").asText()).isEqualTo("MAPPING_PENDING");
    assertThat(data.path("mappingCandidates")).isEmpty();
    assertThat(missingKinds(data)).contains("MAPPING");
  }

  @Test
  void nestedRowArrayUnderEnvelopeIsLocatedAndConfirmed() throws Exception {
    String document = """
        {
          "openapi": "3.0.3",
          "info": {"title": "T", "version": "1"},
          "paths": {
            "/players": {
              "get": {
                "operationId": "listPlayers",
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": {
                          "type": "object",
                          "properties": {
                            "data": {"type": "object", "properties": {
                              "rows": {"type": "array", "items": {
                                "type": "object",
                                "required": ["id"],
                                "properties": {
                                  "id": {"type": "integer"},
                                  "name": {"type": "string"}}}}}},
                            "next": {"type": "string"},
                            "has_next": {"type": "boolean"}
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
        """;
    // 唯一嵌套行数组 data.rows：先展示确定性候选（id/name，不含外壳字段）
    JsonNode data = previewOk(document, admin, null, params("GET /players"));
    assertThat(data.path("mappingCandidates")).hasSize(2);
    assertThat(field(data.path("mappingCandidates"), "id").path("valueType").asText())
        .isEqualTo("INTEGER");
    assertThat(data.path("status").asText()).isEqualTo("MAPPING_PENDING");

    // 全确认 + itemsField=data.rows → REGISTERED_CAPABLE
    JsonNode confirmed = previewOk(document, admin, null, withSelection(params("GET /players"),
        "{\"mappings\":[{\"physical\":\"id\",\"logical\":\"id\"},"
            + "{\"physical\":\"name\",\"logical\":\"name\"}],\"paginationSlot\":\"CURSOR\","
            + "\"paginationForm\":{\"itemsField\":\"data.rows\",\"hasNextField\":\"has_next\","
            + "\"nextCursorField\":\"next\",\"cursorParam\":\"cursor\",\"pageSize\":10,"
            + "\"maxRequests\":100,\"maxRows\":1000,\"maxBytes\":1048576,"
            + "\"maxDurationMs\":60000}}"));
    assertThat(confirmed.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");
    assertThat(confirmed.path("missing")).isEmpty();
  }

  @Test
  void multipleRowArraysRequireExplicitItemsFieldSelection() throws Exception {
    String document = """
        {
          "openapi": "3.0.3",
          "info": {"title": "T", "version": "1"},
          "paths": {
            "/players": {
              "get": {
                "operationId": "listPlayers",
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": {
                          "type": "object",
                          "properties": {
                            "rows": {"type": "array", "items": {
                              "type": "object", "properties": {"a": {"type": "string"}}}},
                            "other": {"type": "array", "items": {
                              "type": "object", "properties": {"b": {"type": "string"}}}},
                            "has_next": {"type": "boolean"}
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
        """;
    // 无人工选择：多候选不任选第一个 → 零候选 + MAPPING 缺口
    JsonNode unselected = previewOk(document, admin, null, params("GET /players"));
    assertThat(unselected.path("mappingCandidates")).isEmpty();
    assertThat(missingKinds(unselected)).contains("MAPPING");

    // 选择 other → 重算值域 = b（不沿用 rows 的 a）
    JsonNode other = previewOk(document, admin, null, withSelection(params("GET /players"),
        "{\"mappings\":[{\"physical\":\"b\",\"logical\":\"b\"}],\"paginationSlot\":\"PAGED\","
            + "\"paginationForm\":{\"itemsField\":\"other\",\"hasNextField\":\"has_next\","
            + "\"pageParam\":\"page\",\"pageSizeParam\":\"page_size\",\"pageSize\":10,"
            + "\"maxRequests\":100,\"maxRows\":1000,\"maxBytes\":1048576,"
            + "\"maxDurationMs\":60000}}"));
    assertThat(other.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");

    // 选择 rows → 值域 = a
    JsonNode rows = previewOk(document, admin, null, withSelection(params("GET /players"),
        "{\"mappings\":[{\"physical\":\"a\",\"logical\":\"a\"}],\"paginationSlot\":\"PAGED\","
            + "\"paginationForm\":{\"itemsField\":\"rows\",\"hasNextField\":\"has_next\","
            + "\"pageParam\":\"page\",\"pageSizeParam\":\"page_size\",\"pageSize\":10,"
            + "\"maxRequests\":100,\"maxRows\":1000,\"maxBytes\":1048576,"
            + "\"maxDurationMs\":60000}}"));
    assertThat(rows.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");

    // itemsField 指向不可定位字段 → 零候选 + PAGINATION_FORM 缺口；确认集为空（非候选
    // 确认本身即 fail closed 拒绝，另行覆盖），不得 REGISTERED_CAPABLE
    JsonNode bogus = previewOk(document, admin, null, withSelection(params("GET /players"),
        "{\"mappings\":[],\"paginationSlot\":\"PAGED\","
            + "\"paginationForm\":{\"itemsField\":\"has_next\",\"hasNextField\":\"has_next\","
            + "\"pageParam\":\"page\",\"pageSizeParam\":\"page_size\",\"pageSize\":10,"
            + "\"maxRequests\":100,\"maxRows\":1000,\"maxBytes\":1048576,"
            + "\"maxDurationMs\":60000}}"));
    assertThat(bogus.path("status").asText()).isEqualTo("MAPPING_PENDING");
    assertThat(missingKinds(bogus)).contains("PAGINATION_FORM");
  }

  @Test
  void emptyRowSchemaKeepsMappingGap() throws Exception {
    // 行数组元素为自由 object（无 properties）→ 零可用行字段 → MAPPING 缺口
    String document = docWithRowSchema("{\"type\":\"object\"}");
    JsonNode data = previewOk(document, admin, null, params("GET /players"));
    assertThat(data.path("mappingCandidates")).isEmpty();
    assertThat(missingKinds(data)).contains("MAPPING");
    assertThat(data.path("status").asText()).isEqualTo("MAPPING_PENDING");
  }

  @Test
  void localRefRowSchemaResolvesThroughRealParser() throws Exception {
    String document = """
        {
          "openapi": "3.0.3",
          "info": {"title": "T", "version": "1"},
          "paths": {
            "/players": {
              "get": {
                "operationId": "listPlayers",
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": {"$ref": "#/components/schemas/Envelope"}
                      }
                    }
                  }
                }
              }
            }
          },
          "components": {
            "schemas": {
              "Envelope": {"type": "object", "properties": {
                "items": {"type": "array", "items": {"$ref": "#/components/schemas/Row"}},
                "has_next": {"type": "boolean"}}},
              "Row": {"type": "object", "required": ["id"], "properties": {
                "id": {"type": "integer"},
                "name": {"type": "string"}}}
            }
          }
        }
        """;
    JsonNode data = previewOk(document, admin, null, params("GET /players"));
    assertThat(data.path("mappingCandidates")).hasSize(2);
    JsonNode confirmed = previewOk(document, admin, null, withSelection(params("GET /players"),
        "{\"mappings\":[{\"physical\":\"id\",\"logical\":\"id\"},"
            + "{\"physical\":\"name\",\"logical\":\"name\"}],\"paginationSlot\":\"PAGED\","
            + "\"paginationForm\":{\"itemsField\":\"items\",\"hasNextField\":\"has_next\","
            + "\"pageParam\":\"page\",\"pageSizeParam\":\"page_size\",\"pageSize\":10,"
            + "\"maxRequests\":100,\"maxRows\":1000,\"maxBytes\":1048576,"
            + "\"maxDurationMs\":60000}}"));
    assertThat(confirmed.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");
  }

  // ---- H03-OPENAPI-PREVIEW-ROWS-01（R3）：字面点键不可伪装为嵌套地址 ----

  @Test
  void literalDotKeyRowArrayIsNotAddressableAndNestedAddressStaysUnique() throws Exception {
    // 字面属性 "data.rows"（行字段 wrong）与嵌套 data→rows（行字段 id）：
    // 字面键含点不可按 DOT_PATH 单段语义寻址（运行期 resolve 按点分段逐层读取）→ 整棵排除，
    // 唯一真实可寻址地址 = 嵌套 data.rows；结果与两键声明顺序无关（不靠文档顺序选首项）。
    String literalFirst = """
        {"type":"object","properties":{
          "data.rows":{"type":"array","items":{"type":"object","properties":{"wrong":{"type":"string"}}}},
          "data":{"type":"object","properties":{"rows":{"type":"array","items":{
            "type":"object","properties":{"id":{"type":"integer"}}}}}},
          "has_next":{"type":"boolean"}}}
        """;
    String literalLast = """
        {"type":"object","properties":{
          "data":{"type":"object","properties":{"rows":{"type":"array","items":{
            "type":"object","properties":{"id":{"type":"integer"}}}}}},
          "data.rows":{"type":"array","items":{"type":"object","properties":{"wrong":{"type":"string"}}}},
          "has_next":{"type":"boolean"}}}
        """;
    assertCollisionOutcome(literalFirst);
    assertCollisionOutcome(literalLast);
  }

  private void assertCollisionOutcome(String schema) throws Exception {
    String document = openapiDocument("3.0.3", schema);
    // 无人工选择：唯一可寻址行数组展示其行字段 id；字面键行字段 wrong 不进候选
    JsonNode unselected = previewOk(document, admin, null, params("GET /players"));
    assertThat(field(unselected.path("mappingCandidates"), "id").path("valueType").asText())
        .isEqualTo("INTEGER");
    assertThat(unselected.path("mappingCandidates").toString()).doesNotContain("wrong");

    // 旧 physical（字面键行字段 wrong）确认 → fail closed NOT_IN_CANDIDATES
    JsonNode wrong = previewRejected(document, admin, withSelection(params("GET /players"),
        "{\"mappings\":[" + mapping("wrong") + "],\"paginationSlot\":\"PAGED\",\"paginationForm\":"
            + pagedForm("data.rows") + "}"));
    assertThat(code(wrong)).isEqualTo("OPENAPI_MAPPING_NOT_IN_CANDIDATES");

    // 真实嵌套地址确认 id → REGISTERED_CAPABLE（与运行期 resolve 读取域一致）
    JsonNode real = previewOk(document, admin, null, withSelection(params("GET /players"),
        "{\"mappings\":[" + mapping("id") + "],\"paginationSlot\":\"PAGED\",\"paginationForm\":"
            + pagedForm("data.rows") + "}"));
    assertThat(real.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");
  }

  @Test
  void literalDotKeyOnlyRowArrayKeepsMappingAndFormGaps() throws Exception {
    // 仅字面点键行数组：不可寻址 → 零候选 + MAPPING 缺口；itemsField 指向它 → 不命中
    // 任何可定位行数组 → PAGINATION_FORM 缺口；不回退外壳映射（has_next 不充作行字段）
    String document = openapiDocument("3.0.3", """
        {"type":"object","properties":{
          "data.rows":{"type":"array","items":{"type":"object","properties":{"wrong":{"type":"string"}}}},
          "has_next":{"type":"boolean"}}}
        """);
    JsonNode unselected = previewOk(document, admin, null, params("GET /players"));
    assertThat(unselected.path("mappingCandidates")).isEmpty();
    assertThat(missingKinds(unselected)).contains("MAPPING");
    assertThat(fieldKinds(unselected.path("paginationHints"), "data.rows")).isEmpty(); // 建议同源规则

    JsonNode selected = previewOk(document, admin, null, withSelection(params("GET /players"),
        "{\"mappings\":[],\"paginationSlot\":\"PAGED\",\"paginationForm\":"
            + pagedForm("data.rows") + "}"));
    assertThat(selected.path("status").asText()).isEqualTo("MAPPING_PENDING");
    assertThat(missingKinds(selected)).contains("MAPPING", "PAGINATION_FORM");
  }

  // ---- H03-OPENAPI-PREVIEW-PATH-01（R3）：多行终止符值不再被放行 ----

  @Test
  void multiLineTerminatorPathValuesAreRejectedWithExactlyOneAudit() throws Exception {
    Map<String, Object> template = params("GET /players/{playerId}");
    List<String> bad = List.of("a\nb\nc", "a\r\nb", "a\nb", "a\tb");
    long before = rejectedCount();
    for (String value : bad) {
      Map<String, Object> request = new java.util.LinkedHashMap<>(template);
      request.put("pathParamValues", "{\"playerId\":" + json.writeValueAsString(value) + "}");
      JsonNode fields = previewRejected(baseDocument(), admin, request);
      assertThat(code(fields)).as("value with %s LF/CRLF", value.length()).isEqualTo("VALIDATION_ERROR");
      // FAILED/errors 无原值/原路径
      assertThat(fields.toString()).doesNotContain("/players/{playerId}");
    }
    assertThat(rejectedCount()).isEqualTo(before + bad.size()); // 授权后失败恰一 REJECTED
    // 合法值对照仍通过
    Map<String, Object> valid = new java.util.LinkedHashMap<>(template);
    valid.put("pathParamValues", "{\"playerId\":\"42\"}");
    JsonNode ok = previewOk(baseDocument(), admin, null, valid);
    assertThat(ok.path("status").asText()).isEqualTo("MAPPING_PENDING");
  }

  // ---- H03-OPENAPI-PREVIEW-COMPOSITION-01（R3）：allOf 有效 required 并集 ----

  @Test
  void requiredFromAnyAllOfBranchMeetsNullableDeclarationIsRejected() throws Exception {
    // required 来自父层/兄弟分支/反向（可空属性在父层、required 在成员），成员顺序交换，
    // 三种批准可空形式（3.0 sibling true、3.1 type 数组、3.1 anyOf 双成员）经真实 parser/service
    // 全部拒绝 NULLABLE_REQUIRED_CONFLICT，不再假 REGISTERED_CAPABLE。
    List<String[]> cases = List.of(
        new String[]{"3.0.3", """
            {"type":"object","required":["id"],"allOf":[
              {"type":"object","properties":{"id":{"type":"string","nullable":true}}}]}"""},
        new String[]{"3.0.3", """
            {"type":"object","allOf":[
              {"type":"object","required":["id"]},
              {"type":"object","properties":{"id":{"type":"string","nullable":true}}}]}"""},
        new String[]{"3.0.3", """
            {"type":"object","allOf":[
              {"type":"object","properties":{"id":{"type":"string","nullable":true}}},
              {"type":"object","required":["id"]}]}"""},
        new String[]{"3.0.3", """
            {"type":"object","properties":{"id":{"type":"string","nullable":true}},
              "allOf":[{"type":"object","required":["id"]}]}"""},
        new String[]{"3.1.0", """
            {"type":"object","required":["id"],"allOf":[
              {"type":"object","properties":{"id":{"type":["string","null"]}}}]}"""},
        new String[]{"3.1.0", """
            {"type":"object","allOf":[
              {"type":"object","required":["id"]},
              {"type":"object","properties":{"id":{"type":["string","null"]}}}]}"""},
        new String[]{"3.1.0", """
            {"type":"object","allOf":[
              {"type":"object","properties":{"id":{"type":["string","null"]}}},
              {"type":"object","required":["id"]}]}"""},
        new String[]{"3.1.0", """
            {"type":"object","allOf":[
              {"type":"object","required":["id"]},
              {"type":"object","properties":{"id":{"anyOf":[{"type":"string"},{"type":"null"}]}}}]}"""});
    for (String[] one : cases) {
      long before = rejectedCount();
      JsonNode fields = previewRejected(docWithRowSchemaVersion(one[0], one[1]), admin,
          params("GET /players"));
      assertThat(code(fields)).as("openapi %s row %s", one[0], one[1].replace("\n", ""))
          .isEqualTo("OPENAPI_MAPPING_NULLABLE_REQUIRED_CONFLICT");
      assertThat(rejectedCount()).isEqualTo(before + 1); // 授权后失败恰一 REJECTED
    }
  }

  @Test
  void allOfRequiredMergePositivesAndConflictControl() throws Exception {
    // 非可空必填正例：父 required:[id]，成员补 name → REGISTERED_CAPABLE
    JsonNode required = previewOk(docWithRowSchema("""
        {"type":"object","required":["id"],"allOf":[
          {"type":"object","properties":{"id":{"type":"integer"}}},
          {"type":"object","properties":{"name":{"type":"string"}}}]}"""),
        admin, null, withSelection(params("GET /players"),
            "{\"mappings\":[" + mapping("id") + "," + mapping("name")
                + "],\"paginationSlot\":\"PAGED\",\"paginationForm\":" + pagedForm("items") + "}"));
    assertThat(required.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");

    // 非必填可空正例：成员声明 note nullable、无任何 required → 可登记且 nullable=true
    JsonNode optionalNullable = previewOk(docWithRowSchema("""
        {"type":"object","allOf":[
          {"type":"object","properties":{"id":{"type":"integer"}}},
          {"type":"object","properties":{"note":{"type":"string","nullable":true}}}]}"""),
        admin, null, withSelection(params("GET /players"),
            "{\"mappings\":[" + mapping("id") + "," + mapping("note")
                + "],\"paginationSlot\":\"PAGED\",\"paginationForm\":" + pagedForm("items") + "}"));
    assertThat(optionalNullable.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");
    assertThat(field(optionalNullable.path("mappingCandidates"), "note").path("nullable").asBoolean())
        .isTrue();

    // 兼容 allOf 合并：两支同名同型 → 单候选（required 并集不改变合并语义）
    JsonNode merged = previewOk(docWithRowSchema("""
        {"type":"object","allOf":[
          {"type":"object","properties":{"id":{"type":"integer"}}},
          {"type":"object","properties":{"id":{"type":"integer"}}}]}"""),
        admin, null, params("GET /players"));
    assertThat(merged.path("mappingCandidates")).hasSize(1);

    // 同名类型冲突对照仍拒绝
    JsonNode conflict = previewRejected(docWithRowSchema("""
        {"type":"object","allOf":[
          {"type":"object","properties":{"id":{"type":"integer"}}},
          {"type":"object","properties":{"id":{"type":"string"}}}]}"""),
        admin, params("GET /players"));
    assertThat(code(conflict)).isEqualTo("OPENAPI_MAPPING_CONFLICT");
  }

  // ---- H03-OPENAPI-PREVIEW-NUMBER-01：精确整数性与窄化范围 ----

  @Test
  void fractionalAndHugeBudgetValuesNeverRegisterCapable() throws Exception {
    List<String[]> fractional = List.of(
        new String[]{"maxRequests", "100.9"}, new String[]{"maxRows", "1000.9"},
        new String[]{"maxBytes", "1048576.9"}, new String[]{"maxDurationMs", "60000.9"});
    for (String[] one : fractional) {
      JsonNode data = previewOk(baseDocument(), admin, null, withSelection(params("GET /players"),
          selections("PAGED", """
              {"itemsField":"items","hasNextField":"has_next","pageParam":"page",
               "pageSizeParam":"page_size","pageSize":10,"maxRequests":100,"maxRows":1000,
               "maxBytes":1048576,"maxDurationMs":60000,
               "%s":%s}""".formatted(one[0], one[1]))));
      assertThat(data.path("status").asText()).as("field %s = %s", one[0], one[1])
          .isEqualTo("MAPPING_PENDING");
      assertThat(missingKinds(data)).contains("BUDGET");
    }
    // 巨大整数回绕对照：maxRows=2^64 与 pageSize 超出 int 范围
    JsonNode hugeRows = previewOk(baseDocument(), admin, null, withSelection(params("GET /players"),
        selections("PAGED", """
            {"itemsField":"items","hasNextField":"has_next","pageParam":"page",
             "pageSizeParam":"page_size","pageSize":10,"maxRequests":100,
             "maxRows":18446744073709552616,"maxBytes":1048576,"maxDurationMs":60000}""")));
    assertThat(hugeRows.path("status").asText()).isEqualTo("MAPPING_PENDING");
    assertThat(missingKinds(hugeRows)).contains("BUDGET");

    JsonNode hugePageSize = previewOk(baseDocument(), admin, null, withSelection(params("GET /players"),
        selections("PAGED", """
            {"itemsField":"items","hasNextField":"has_next","pageParam":"page",
             "pageSizeParam":"page_size","pageSize":4294967306,"maxRequests":100,"maxRows":1000,
             "maxBytes":1048576,"maxDurationMs":60000}""")));
    assertThat(hugePageSize.path("status").asText()).isEqualTo("MAPPING_PENDING");
    assertThat(missingKinds(hugePageSize)).contains("PAGINATION_FORM");

    // 字符串数值仍支持且不截断（合法对照 → REGISTERED_CAPABLE）
    JsonNode textual = previewOk(baseDocument(), admin, null, withSelection(params("GET /players"),
        selections("PAGED", """
            {"itemsField":"items","hasNextField":"has_next","pageParam":"page",
             "pageSizeParam":"page_size","pageSize":"10","maxRequests":"100","maxRows":"1000",
             "maxBytes":"1048576","maxDurationMs":"60000"}""")));
    assertThat(textual.path("status").asText()).isEqualTo("REGISTERED_CAPABLE");

    // 超出业务域上限的合法整数（V01 对照：maxRequests 上界 100000）
    JsonNode overDomain = previewOk(baseDocument(), admin, null, withSelection(params("GET /players"),
        selections("PAGED", """
            {"itemsField":"items","hasNextField":"has_next","pageParam":"page",
             "pageSizeParam":"page_size","pageSize":10,"maxRequests":100001,"maxRows":1000,
             "maxBytes":1048576,"maxDurationMs":60000}""")));
    assertThat(overDomain.path("status").asText()).isEqualTo("MAPPING_PENDING");
    assertThat(missingKinds(overDomain)).contains("PAGINATION_FORM");
  }

  // ---- H03-OPENAPI-PREVIEW-PATH-01：最终路径复验 ----

  @Test
  void pathParamForbiddenFormsAreRejectedOnFinalPath() throws Exception {
    Map<String, Object> template = params("GET /players/{playerId}");
    // #、反斜杠、%、..、//、空白（对照合法值 42）
    for (String bad : List.of("bad#fragment", "bad\\segment", "bad%20x", "a..b", "a//b", "a b")) {
      Map<String, Object> request = new java.util.LinkedHashMap<>(template);
      request.put("pathParamValues", "{\"playerId\":" + json.writeValueAsString(bad) + "}");
      JsonNode fields = previewRejected(baseDocument(), admin, request);
      assertThat(code(fields)).as("value %s", bad).isEqualTo("VALIDATION_ERROR");
      assertThat(fields.toString()).doesNotContain(bad); // 无自由值泄漏
    }
    Map<String, Object> valid = new java.util.LinkedHashMap<>(template);
    valid.put("pathParamValues", "{\"playerId\":\"42\"}");
    JsonNode ok = previewOk(baseDocument(), admin, null, valid);
    assertThat(ok.path("status").asText()).isEqualTo("MAPPING_PENDING");
  }

  @Test
  void adjacentSegmentSubstitutionBoundariesAreRejected() throws Exception {
    // 相邻片段拼接才出现的禁用形式：/p/{a}{b}，a="x." + b=".y" → 拼接出 ".."
    String document = docWithTemplatePath("/p/{a}{b}");
    JsonNode fields = previewRejected(document, admin, Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /p/{a}{b}",
        "pathParamValues", "{\"a\":\"x.\",\"b\":\".y\"}"));
    assertThat(code(fields)).isEqualTo("VALIDATION_ERROR");

    // 值携带花括号 → 残留模板形态 → 拒绝（不自动编码/删除字符）
    JsonNode braces = previewRejected(document, admin, Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /p/{a}{b}",
        "pathParamValues", "{\"a\":\"{c}\",\"b\":\"y\"}"));
    assertThat(code(braces)).isEqualTo("VALIDATION_ERROR");

    // 相邻片段 + 换行终止符值 → 共享规则拒绝（H03-OPENAPI-PREVIEW-PATH-01 R3）
    JsonNode newlineAdjacent = previewRejected(document, admin, Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /p/{a}{b}",
        "pathParamValues", "{\"a\":\"x\\ny\",\"b\":\"y\"}"));
    assertThat(code(newlineAdjacent)).isEqualTo("VALIDATION_ERROR");

    // 合法拼接对照
    Map<String, Object> ok = new java.util.LinkedHashMap<>(Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /p/{a}{b}",
        "pathParamValues", "{\"a\":\"x\",\"b\":\"y\"}"));
    JsonNode data = previewOk(document, admin, null, ok);
    assertThat(data.path("status").asText()).isEqualTo("MAPPING_PENDING");
  }

  private String docWithTemplatePath(String template) {
    return """
        {
          "openapi": "3.0.3",
          "info": {"title": "T", "version": "1"},
          "paths": {
            "%s": {
              "get": {
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": {"type": "object", "properties": {
                          "items": {"type": "array", "items": {
                            "type": "object", "properties": {"id": {"type": "integer"}}}}}}
                      }
                    }
                  }
                }
              }
            }
          }
        }
        """.formatted(template);
  }

  // ---- 缺口面 ----

  @Test
  void mutuallyExclusiveFormBudgetAndFormGapsStayMappingPending() throws Exception {
    Map<String, Object> common = params("GET /players");
    // 互斥槽位：PAGED 表单混入 cursor 字段 → PAGINATION_FORM 缺口，不误判为 REGISTERED_CAPABLE
    JsonNode mixed = previewOk(baseDocument(), admin, null, withSelection(common, selections("PAGED", """
        {"itemsField":"items","hasNextField":"has_next","pageParam":"page",
         "pageSizeParam":"page_size","pageSize":10,"cursorParam":"cursor",
         "maxRequests":100,"maxRows":1000,"maxBytes":1048576,"maxDurationMs":60000}""")));
    assertThat(mixed.path("status").asText()).isEqualTo("MAPPING_PENDING");
    assertThat(missingKinds(mixed)).contains("PAGINATION_FORM");

    // 缺一类预算 → BUDGET 缺口；不提供默认预算
    JsonNode noDuration = previewOk(baseDocument(), admin, null, withSelection(common, selections("PAGED", """
        {"itemsField":"items","hasNextField":"has_next","pageParam":"page",
         "pageSizeParam":"page_size","pageSize":10,"maxRequests":100,"maxRows":1000,
         "maxBytes":1048576}""")));
    assertThat(noDuration.path("status").asText()).isEqualTo("MAPPING_PENDING");
    assertThat(missingKinds(noDuration)).contains("BUDGET");

    // 确认槽位但缺表单 → PAGINATION_FORM 缺口
    JsonNode noForm = previewOk(baseDocument(), admin, null, withSelection(common,
        "{\"mappings\":[],\"paginationSlot\":\"PAGED\"}"));
    assertThat(missingKinds(noForm)).contains("PAGINATION_FORM");
  }

  @Test
  void forgedPhysicalDuplicateAndInvalidLogicalAreFailClosed() throws Exception {
    Map<String, Object> common = params("GET /players");
    JsonNode forged = previewRejected(baseDocument(), admin, withSelection(common,
        "{\"mappings\":[{\"physical\":\"bogus.path\",\"logical\":\"bogus.path\"}]}"));
    assertThat(code(forged)).isEqualTo("OPENAPI_MAPPING_NOT_IN_CANDIDATES");

    // 外壳字段（has_next）不是行映射候选 → 伪造确认 fail closed
    JsonNode envelope = previewRejected(baseDocument(), admin, withSelection(common,
        "{\"mappings\":[{\"physical\":\"has_next\",\"logical\":\"has_next\"}]}"));
    assertThat(code(envelope)).isEqualTo("OPENAPI_MAPPING_NOT_IN_CANDIDATES");

    JsonNode duplicated = previewRejected(baseDocument(), admin, withSelection(common,
        "{\"mappings\":[{\"physical\":\"id\",\"logical\":\"same\"},"
            + "{\"physical\":\"name\",\"logical\":\"same\"}]}"));
    assertThat(code(duplicated)).isEqualTo("OPENAPI_MAPPING_NAME_DUP");

    JsonNode invalid = previewRejected(baseDocument(), admin, withSelection(common,
        "{\"mappings\":[{\"physical\":\"id\",\"logical\":\"bad name\"}]}"));
    assertThat(code(invalid)).isEqualTo("OPENAPI_MAPPING_NAME_INVALID");
  }

  // ---- operation 选择反例 ----

  @Test
  void notFoundAndMismatchAreSplitWithDeclaredKeyFacts() throws Exception {
    long before = rejectedCount();
    String traceId = "trace-notfound-" + UUID.randomUUID();
    JsonNode notFound = previewRejected(baseDocument(), admin, withTrace(Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /missing"), traceId));
    assertThat(code(notFound)).isEqualTo("OPENAPI_OPERATION_NOT_FOUND");
    assertThat(notFound.has("operation")).isFalse(); // 定位失败 → operation null
    assertThat(notFound.path("documentSha256").asText()).hasSize(64);
    JsonNode audit = rejectedAudit(traceId);
    JsonNode detail = json.readTree(audit.path("detail").asText());
    assertThat(detail.path("stage").asText()).isEqualTo("preview");
    assertThat(detail.path("operationDigest").asText()).isEqualTo(sha256Hex("GET /missing"));
    assertThat(detail.path("operationIdPresent").asBoolean()).isFalse();
    assertThat(audit.path("detail").asText()).doesNotContain("/missing").doesNotContain("GET /");

    // 文档声明 operationId 而请求不一致 → MISMATCH；operationIdPresent 严格取请求事实
    String mismatchTrace = "trace-mismatch-" + UUID.randomUUID();
    JsonNode mismatch = previewRejected(baseDocument(), admin, withTrace(withSelection(Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /players",
        "operationId", "other"), null), mismatchTrace));
    assertThat(code(mismatch)).isEqualTo("OPENAPI_OPERATION_MISMATCH");
    JsonNode mismatchDetail = json.readTree(rejectedAudit(mismatchTrace).path("detail").asText());
    assertThat(mismatchDetail.path("operationIdPresent").asBoolean()).isTrue();
    assertThat(mismatchDetail.path("operationDigest").asText()).isEqualTo(sha256Hex("GET /players"));

    // 文档未声明 operationId（GET /teams）而请求携带 → MISMATCH
    JsonNode carried = previewRejected(baseDocument(), admin, Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /teams",
        "operationId", "anyId"));
    assertThat(code(carried)).isEqualTo("OPENAPI_OPERATION_MISMATCH");
    assertThat(rejectedCount()).isEqualTo(before + 3);
  }

  @Test
  void pathParamMissingInvalidLiteralAndValidValue() throws Exception {
    Map<String, Object> template = Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /players/{playerId}");
    JsonNode missing = previewRejected(baseDocument(), admin, template);
    assertThat(code(missing)).isEqualTo("OPENAPI_OPERATION_PATH_PARAM_MISSING");

    JsonNode invalid = previewRejected(baseDocument(), admin, Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /players/{playerId}",
        "pathParamValues", "{\"playerId\":\"a b\"}"));
    assertThat(code(invalid)).isEqualTo("VALIDATION_ERROR");

    JsonNode valid = previewOk(baseDocument(), admin, null, Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "GET /players/{playerId}",
        "pathParamValues", "{\"playerId\":\"42\"}"));
    assertThat(valid.path("status").asText()).isEqualTo("MAPPING_PENDING");
  }

  @Test
  void nonGetAndNotSelectedAndMissingParamsAreRejected() throws Exception {
    long before = rejectedCount();
    JsonNode postKey = previewRejected(baseDocument(), admin, Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3", "operationKey", "POST /teams"));
    assertThat(code(postKey)).isEqualTo("VALIDATION_ERROR");

    JsonNode notSelected = previewRejected(baseDocument(), admin, Map.of(
        "dataSourceId", "7", "dataSourceConfigVersion", "3"));
    assertThat(code(notSelected)).isEqualTo("OPENAPI_OPERATION_NOT_SELECTED");
    JsonNode detail = json.readTree(rejectedAuditFromLastEnvelope().path("detail").asText());
    assertThat(detail.has("operationMethod")).isFalse();
    assertThat(detail.has("operationDigest")).isFalse();
    assertThat(detail.has("operationIdPresent")).isFalse();

    // dataSourceId/dataSourceConfigVersion 必填
    JsonNode noSource = previewRejected(baseDocument(), admin,
        Map.of("dataSourceConfigVersion", "3", "operationKey", "GET /players"));
    assertThat(code(noSource)).isEqualTo("VALIDATION_ERROR");
    assertThat(rejectedCount()).isEqualTo(before + 3);
  }

  // ---- 权限 ----

  @Test
  void previewRequiresAdminAndConfigWrite() throws Exception {
    mvc.perform(previewRequest(baseDocument(), null, params("GET /players")))
        .andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(401));
    mvc.perform(previewRequest(baseDocument(), operator, params("GET /players")))
        .andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(403));
  }

  // ---- 映射 fail-closed 反例（fixture 作为行 schema 经 items 元素触达） ----

  @Test
  void mappingFailuresAreFailClosedWithExactlyOneRejectedAudit() throws Exception {
    List<String[]> cases = List.of(
        new String[]{"{\"type\":\"object\",\"properties\":{\"p\":{\"oneOf\":"
            + "[{\"type\":\"integer\"},{\"type\":\"string\"}]}}}", "OPENAPI_MAPPING_POLYMORPHIC"},
        new String[]{"{\"type\":\"object\",\"required\":[\"p\"],"
            + "\"properties\":{\"p\":{\"type\":\"string\",\"nullable\":true}}}",
            "OPENAPI_MAPPING_NULLABLE_REQUIRED_CONFLICT"},
        new String[]{"{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"array\","
            + "\"items\":{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}}}}}}",
            "OPENAPI_MAPPING_ARRAY_OF_OBJECTS"},
        new String[]{"{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"object\","
            + "\"additionalProperties\":{\"type\":\"string\"}}}}", "OPENAPI_MAPPING_DYNAMIC_KEYS"},
        new String[]{"{\"type\":\"object\",\"properties\":{\"p\":{}}}", "OPENAPI_MAPPING_UNTYPED"},
        new String[]{"{\"type\":\"object\",\"properties\":{\"p\":{\"type\":\"string\","
            + "\"format\":\"byte\"}}}", "OPENAPI_MAPPING_UNSUPPORTED_FORMAT"},
        new String[]{"{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":"
            + "\"#/components/schemas/Self\"}}}", "OPENAPI_REF_CYCLE"},
        new String[]{wideSchema(201), "OPENAPI_LIMIT_SCHEMAS_EXCEEDED"},
        new String[]{deepSchema(60), "OPENAPI_PARSE_DEPTH_EXCEEDED"});
    for (String[] one : cases) {
      long before = rejectedCount();
      long parsedBefore = parsedCount();
      String traceId = "trace-map-" + UUID.randomUUID();
      String document = "OPENAPI_REF_CYCLE".equals(one[1]) ? recursiveDocument()
          : docWithRowSchema(one[0]);
      JsonNode fields = previewRejected(document, admin, withTrace(params("GET /players"), traceId));
      assertThat(fields.path("errors").get(0).path("code").asText()).isEqualTo(one[1]);
      assertThat(fields.has("mappingCandidates")).isFalse();
      assertThat(fields.has("paginationHints")).isFalse();
      assertThat(fields.has("missing")).isFalse();
      assertThat(rejectedCount()).isEqualTo(before + 1); // 恰一 REJECTED
      assertThat(parsedCount()).isEqualTo(parsedBefore); // 无 PARSED
    }
  }

  // ---- N21b：敏感原文零泄漏 ----

  @Test
  void sensitiveNamesNeverLeakIntoFailedResponseLogsOrAudit() throws Exception {
    String document = """
        {
          "openapi": "3.0.3",
          "info": {"title": "T", "version": "1"},
          "paths": {
            "%s": {
              "get": {
                "operationId": "%s",
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": {
                          "type": "object",
                          "properties": {
                            "items": {"type": "array", "items": {
                              "type": "object",
                              "properties": {
                                "sentinel-oneof": {"oneOf": [{"type": "integer"}, {"type": "string"}]}
                              }
                            }}
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
        """.formatted(SENSITIVE_PATH, SENSITIVE_OPERATION_ID);
    String traceId = "trace-leak-" + UUID.randomUUID();
    Map<String, Object> request = new java.util.LinkedHashMap<>(params("GET " + SENSITIVE_PATH));
    request.put("operationId", SENSITIVE_OPERATION_ID);
    JsonNode fields = previewRejected(document, admin, withTrace(request, traceId));
    assertThat(code(fields)).isEqualTo("OPENAPI_MAPPING_POLYMORPHIC");
    JsonNode operation = fields.path("operation");
    assertThat(operation.path("operationMethod").asText()).isEqualTo("GET");
    assertThat(operation.path("operationDigest").asText()).isEqualTo(sha256Hex("GET " + SENSITIVE_PATH));
    assertThat(operation.path("operationIdPresent").asBoolean()).isTrue();

    String body = lastBody();
    assertThat(body).doesNotContain(SENSITIVE_OPERATION_ID).doesNotContain("secret-tenant")
        .doesNotContain("sentinel-oneof").doesNotContain(SENSITIVE_PATH).doesNotContain("paths./");
    assertThat(logs()).doesNotContain(SENSITIVE_OPERATION_ID).doesNotContain("secret-tenant")
        .doesNotContain("sentinel-oneof").doesNotContain(SENSITIVE_PATH);
    String detail = rejectedAudit(traceId).path("detail").asText();
    assertThat(detail).doesNotContain(SENSITIVE_OPERATION_ID).doesNotContain("secret-tenant")
        .doesNotContain("sentinel-oneof").doesNotContain(SENSITIVE_PATH);
    JsonNode auditDetail = json.readTree(detail);
    assertThat(auditDetail.path("operationDigest").asText()).isEqualTo(sha256Hex("GET " + SENSITIVE_PATH));
    assertThat(auditDetail.path("errors").get(0).asText()).isEqualTo("OPENAPI_MAPPING_POLYMORPHIC");
  }

  // ---- 缺租户零审计（适配层前置条件） ----

  @Test
  void previewRejectionsRequireTenantContextAndWriteNothing() {
    OpenApiImportAudit importAudit = context.getBean(OpenApiImportAudit.class);
    com.gmweb.security.TenantContext.Snapshot snapshot = com.gmweb.security.TenantContext.snapshot();
    long before = audits.findByTenantIdOrderByCreatedAtDesc(1L).size();
    try {
      com.gmweb.security.TenantContext.clear();
      var context = new OpenApiPreviewContract.PreviewAuditContext("GET",
          OpenApiDigests.sha256Hex("GET /players"), true, 7L, 3L);
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> importAudit.previewRejected(
              "tenant-probe-actor", "cafe", 3,
              List.of(OpenApiParseContract.OpenApiParseError.ofCode("OPENAPI_OPERATION_NOT_FOUND")),
              context))
          .isInstanceOf(IllegalStateException.class);
      assertThat(audits.findByTenantIdOrderByCreatedAtDesc(1L)).hasSize((int) before); // 零写入
    } finally {
      snapshot.restore();
    }
  }

  // ---- 辅助 ----

  @Autowired org.springframework.context.ApplicationContext context;

  /** GET /players 声明了 operationId → 请求必须携带一致 id；未声明的 operation 不携带。 */
  private Map<String, Object> params(String operationKey) {
    Map<String, Object> params = new java.util.LinkedHashMap<>();
    params.put("dataSourceId", "7");
    params.put("dataSourceConfigVersion", "3");
    params.put("operationKey", operationKey);
    if ("GET /players".equals(operationKey)) {
      params.put("operationId", "listPlayers");
    }
    return params;
  }

  private Map<String, Object> withSelection(Map<String, Object> params, String selections) {
    Map<String, Object> merged = new java.util.LinkedHashMap<>(params);
    merged.put("selections", selections);
    return merged;
  }

  private Map<String, Object> withTrace(Map<String, Object> params, String traceId) {
    Map<String, Object> merged = new java.util.LinkedHashMap<>(params);
    merged.put("traceId", traceId);
    return merged;
  }

  private String selections(String slot, String formJson) {
    StringBuilder mappings = new StringBuilder();
    for (String name : List.of("id", "name", "created_at", "note", "flag", "profile", "tags")) {
      if (mappings.length() > 0) {
        mappings.append(",");
      }
      mappings.append("{\"physical\":\"").append(name).append("\",\"logical\":\"").append(name)
          .append("\"}");
    }
    return "{\"mappings\":[" + mappings + "],\"paginationSlot\":\"" + slot
        + "\",\"paginationForm\":" + formJson.replaceAll("\\s+", "") + "}";
  }

  /** P1 对象行：items 为 array&lt;object&gt; 行数组，行字段在元素 schema 中；外壳字段仅供分页建议。 */
  private String baseDocument() {
    return """
        {
          "openapi": "3.0.3",
          "info": {"title": "T", "version": "1"},
          "paths": {
            "/players": {
              "get": {
                "operationId": "listPlayers",
                "parameters": [
                  {"name": "page", "in": "query", "schema": {"type": "integer"}},
                  {"name": "pageSize", "in": "query", "schema": {"type": "integer"}},
                  {"name": "cursor", "in": "query", "schema": {"type": "string"}}
                ],
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": {
                          "type": "object",
                          "required": ["items", "has_next"],
                          "properties": {
                            "items": {"type": "array", "items": {
                              "type": "object",
                              "required": ["id", "name"],
                              "properties": {
                                "id": {"type": "integer"},
                                "name": {"type": "string"},
                                "created_at": {"type": "string", "format": "date-time"},
                                "note": {"type": "string", "nullable": true},
                                "flag": {"type": "string", "enum": ["on", "off"]},
                                "profile": {"type": "object", "properties": {"x": {"type": "string"}}},
                                "tags": {"type": "array", "items": {"type": "string"}}
                              }}},
                            "has_next": {"type": "boolean"},
                            "page": {"type": "integer"},
                            "next_cursor": {"type": "string"}
                          }
                        }
                      }
                    }
                  }
                }
              }
            },
            "/players/{playerId}": {
              "get": {
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": {
                          "type": "object",
                          "properties": {"id": {"type": "integer"}}
                        }
                      }
                    }
                  }
                }
              }
            },
            "/teams": {
              "get": {"responses": {"200": {"description": "ok"}}},
              "post": {"operationId": "createTeam", "responses": {"201": {"description": "ok"}}}
            }
          }
        }
        """;
  }

  /** fixture schema 作为 items 元素（行 schema）：映射拒绝经行数组定位真实触达。 */
  private String docWithRowSchema(String schemaJson) {
    return docWithRowSchemaVersion("3.0.3", schemaJson);
  }

  /** 可指定 OpenAPI 版本的行 schema 文档（D03 COMPOSITION-01 需 3.0.3 与 3.1.0 双版本）。 */
  private String docWithRowSchemaVersion(String openapi, String schemaJson) {
    return openapiDocument(openapi, "{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\",\"items\":"
        + schemaJson + "},\"has_next\":{\"type\":\"boolean\"}}}");
  }

  /** 以给定 200 响应根 schema 构造文档（不额外包裹 items，用于响应根级定位反例）。 */
  private String openapiDocument(String openapi, String responseSchemaJson) {
    return """
        {
          "openapi": "%s",
          "info": {"title": "T", "version": "1"},
          "paths": {
            "/players": {
              "get": {
                "operationId": "listPlayers",
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": %s
                      }
                    }
                  }
                }
              }
            }
          }
        }
        """.formatted(openapi, responseSchemaJson);
  }

  private String pagedForm(String itemsField) {
    return "{\"itemsField\":\"" + itemsField + "\",\"hasNextField\":\"has_next\",\"pageParam\":\"page\","
        + "\"pageSizeParam\":\"page_size\",\"pageSize\":10,\"maxRequests\":100,\"maxRows\":1000,"
        + "\"maxBytes\":1048576,\"maxDurationMs\":60000}";
  }

  private String mapping(String physical) {
    return "{\"physical\":\"" + physical + "\",\"logical\":\"" + physical + "\"}";
  }

  private String recursiveDocument() {
    return """
        {
          "openapi": "3.0.3",
          "info": {"title": "T", "version": "1"},
          "paths": {
            "/players": {
              "get": {
                "operationId": "listPlayers",
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": {"$ref": "#/components/schemas/Self"}
                      }
                    }
                  }
                }
              }
            }
          },
          "components": {
            "schemas": {
              "Self": {
                "type": "object",
                "properties": {
                  "a": {"$ref": "#/components/schemas/Self"}
                }
              }
            }
          }
        }
        """;
  }

  private String wideSchema(int count) {
    StringBuilder sb = new StringBuilder("{\"type\":\"object\",\"properties\":{");
    for (int i = 0; i < count; i++) {
      sb.append(i > 0 ? "," : "").append("\"f").append(i).append("\":{\"type\":\"string\"}");
    }
    return sb.append("}}").toString();
  }

  private String deepSchema(int levels) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < levels; i++) {
      sb.append("{\"type\":\"object\",\"properties\":{\"n\":");
    }
    sb.append("{\"type\":\"string\"}");
    for (int i = 0; i < levels; i++) {
      sb.append("}}");
    }
    return sb.toString();
  }

  private JsonNode previewOk(String document, String token, String traceId,
      Map<String, Object> params) throws Exception {
    MockHttpServletRequestBuilder request = previewRequest(document, token, params);
    if (traceId != null) {
      request.header("X-Trace-Id", traceId);
    }
    var result = mvc.perform(request).andReturn();
    assertThat(result.getResponse().getStatus()).as("body: %s", result.getResponse()
        .getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
    String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    lastBody = body;
    JsonNode envelope = json.readTree(body);
    lastEnvelope = envelope;
    if (traceId != null) {
      assertThat(envelope.path("traceId").asText()).isEqualTo(traceId);
    }
    assertThat(envelope.path("error").isMissingNode()).isTrue();
    return envelope.path("data");
  }

  private JsonNode previewRejected(String document, String token, Map<String, Object> params)
      throws Exception {
    MockHttpServletRequestBuilder request = previewRequest(document, token, params);
    Object traceId = params.get("traceId");
    if (traceId != null) {
      request.header("X-Trace-Id", String.valueOf(traceId));
    }
    var result = mvc.perform(request).andReturn();
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    lastBody = body;
    JsonNode envelope = json.readTree(body);
    lastEnvelope = envelope;
    assertThat(envelope.path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    return envelope.path("error").path("fields");
  }

  private MockHttpServletRequestBuilder previewRequest(String document, String token,
      Map<String, Object> params) {
    MockHttpServletRequestBuilder request = MockMvcRequestBuilders.multipart(PREVIEW_URI)
        .file(new MockMultipartFile("document", "doc-" + UUID.randomUUID() + ".json",
            "application/json", document.getBytes(StandardCharsets.UTF_8)));
    for (Map.Entry<String, Object> entry : params.entrySet()) {
      if (!"traceId".equals(entry.getKey()) && entry.getValue() != null) {
        request.param(entry.getKey(), String.valueOf(entry.getValue()));
      }
    }
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    return request;
  }

  private String lastBody() {
    return lastBody == null ? "" : lastBody;
  }

  private String lastBody;
  private JsonNode lastEnvelope;

  /** 取最近一次响应信封的 traceId（preview 失败字段不含 traceId，信封顶层才有）。 */
  private JsonNode rejectedAuditFromLastEnvelope() throws Exception {
    return rejectedAudit(lastEnvelope.path("traceId").asText());
  }

  private String code(JsonNode fields) {
    return fields.path("errors").get(0).path("code").asText();
  }

  private List<String> missingKinds(JsonNode data) {
    List<String> kinds = new java.util.ArrayList<>();
    data.path("missing").forEach(m -> kinds.add(m.path("kind").asText()));
    return kinds;
  }

  private List<String> fieldKinds(JsonNode hints, String dotPath) {
    List<String> kinds = new java.util.ArrayList<>();
    hints.path("responseFieldCandidates").forEach(h -> {
      if (dotPath.equals(h.path("dotPath").asText())) {
        kinds.add(h.path("kind").asText());
      }
    });
    return kinds;
  }

  private JsonNode field(JsonNode candidates, String physical) {
    for (JsonNode candidate : candidates) {
      if (physical.equals(candidate.path("physical").asText())) {
        return candidate;
      }
    }
    throw new AssertionError("missing candidate " + physical);
  }

  private long rejectedCount() {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction())).count();
  }

  private long parsedCount() {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_PARSED".equals(row.getAction())).count();
  }

  private JsonNode rejectedAudit(String traceId) {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction())
            && traceId.equals(row.getTraceId()))
        .findFirst()
        .map(row -> (JsonNode) json.valueToTree(Map.of(
            "detail", row.getDetail() == null ? "" : row.getDetail(),
            "traceId", row.getTraceId() == null ? "" : row.getTraceId())))
        .orElseThrow(() -> new AssertionError("missing rejected audit " + traceId));
  }

  private String logs() {
    return logCapture.list.stream().map(ILoggingEvent::getFormattedMessage)
        .collect(Collectors.joining("\n"));
  }

  private static String sha256Hex(String text) {
    return OpenApiDigests.sha256Hex(text);
  }

  private String login(String name, String role) throws Exception {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("openapi-preview-password"));
    user.setRole(role);
    user.setTenantId(1L);
    user.setEnabled(true);
    users.save(user);
    String body = mvc.perform(MockMvcRequestBuilders.post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("username", name, "password", "openapi-preview-password"))))
        .andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data").path("token").asText();
  }
}
