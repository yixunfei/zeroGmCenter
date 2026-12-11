package com.gmweb.openapiimport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionForm;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.model.DataSource;
import com.gmweb.model.Game;
import com.gmweb.model.RemoteConnection;
import com.gmweb.model.User;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.routing.DatasetBindingRepository;
import com.gmweb.routing.DatasetRepository;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * H03-OPENAPI-IMPORT-SUBMIT-D01：submit 端点 MockMvc + H2。metadata 由 MockBean 受控，
 * 不启动真实供应商或空转 HTTP 服务器（本路径的网络点是 metadata，不是文档下载）。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:openapiSubmitApi;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false"
})
@AutoConfigureMockMvc(print = org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint.NONE)
class OpenApiSubmitApiTest {

  private static final String URI = "/api/data-platform/openapi/submit";

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users;
  @Autowired DataSourceRepository sources;
  @Autowired RemoteConnectionRepository remotes;
  @Autowired GameRepository games;
  @Autowired DatasetRepository datasets;
  @Autowired DatasetBindingRepository bindings;
  @Autowired AuditLogRepository audits;
  @Autowired com.gmweb.repo.TenantRepository tenantRepository;
  @MockBean DataAccessService dataAccess;

  private String admin;
  private long sourceId;
  private long sourceVersion;
  private long gameId;

  @BeforeEach
  void setup() throws Exception {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    admin = login("oa-sub-" + suffix);
    gameId = game("oa-game-" + suffix);
    long remoteId = remote("oa-remote-" + suffix);
    sourceId = httpSource("oa-http-" + suffix, remoteId);
    sourceVersion = sources.findById(sourceId).orElseThrow().getConfigVersion();
    when(dataAccess.type(anyLong())).thenReturn(ConnectorType.HTTP_JSON);
    when(dataAccess.fields(anyLong(), anyString(), anyString())).thenReturn(List.of(
        new Field("id", ValueType.INTEGER, false),
        new Field("name", ValueType.STRING, true)));
  }

  @Test
  void createNewRegistersDatasetAndBinding() throws Exception {
    MvcResult result = submit(binding("/players"), dataset(gameId, "players"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
    JsonNode data = json.readTree(result.getResponse().getContentAsString()).path("data");
    assertThat(data.path("id").asLong()).isPositive();
    assertThat(datasets.existsByTenantIdAndGameIdAndKey(1L, gameId, "players")).isTrue();
    assertThat(submittedDetails()).anyMatch(detail -> detail.contains("\"bindingAction\":\"CREATE\"")
        && detail.contains("\"operationMethod\":\"GET\"")
        && !detail.contains("/players")
        && !detail.contains("listPlayers"));
  }

  @Test
  void offsetSlotRegistersOnCreateNew() throws Exception {
    String offset = binding("/players").replace("httpPagination", "httpOffsetPagination")
        .replace("\"pageParam\":\"page\"", "\"offsetEchoField\":\"offset\",\"offsetParam\":\"offset\"")
        .replace("\"pageSizeParam\":\"page_size\",\"pageSize\":10", "\"limitParam\":\"limit\",\"limit\":10");
    MvcResult result = submit(offset, dataset(gameId, "offset-slot"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(result.getResponse().getContentAsString()).contains("httpOffsetPagination");
  }

  @Test
  void cursorSlotRegistersOnCreateNew() throws Exception {
    String cursor = binding("/players").replace("httpPagination", "httpCursorPagination")
        .replace("\"pageParam\":\"page\"", "\"nextCursorField\":\"next_cursor\",\"cursorParam\":\"cursor\"")
        .replace("\"pageSizeParam\":\"page_size\",\"pageSize\":10", "\"pageSize\":10");
    MvcResult result = submit(cursor, dataset(gameId, "cursor-slot"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(result.getResponse().getContentAsString()).contains("httpCursorPagination");
  }

  @Test
  void existingWithoutBindingCreatesSecondBinding() throws Exception {
    long datasetId = createdDataset();
    int before = bindings.findByTenantIdAndDatasetIdOrderByIdAsc(1L, datasetId).size();
    MvcResult result = submit(binding("/players", datasetId), null, "EXISTING", datasetId, null, null);
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(bindings.findByTenantIdAndDatasetIdOrderByIdAsc(1L, datasetId)).hasSize(before + 1);
  }

  @Test
  void staleBindingVersionRejectsOnlyTheTargetBinding() throws Exception {
    // N11: a stale version rejects only the addressed binding id.
    long datasetId = createdDataset();
    long first = createdBinding(datasetId, "one");
    long second = createdBinding(datasetId, "two");
    long stale = bindings.findById(first).orElseThrow().getVersion() - 1;
    int rejectedBefore = rejectedDetails().size();
    MvcResult rejected = submit(binding("/players", datasetId), null, "EXISTING", datasetId, first, stale);
    assertThat(rejected.getResponse().getStatus()).isEqualTo(409);
    assertThat(bindings.findById(second).orElseThrow().getName()).contains("two");
    // AUDIT-01：A1 事务拒绝恰一独立失败审计，stage=transaction
    assertThat(rejectedDetails()).hasSize(rejectedBefore + 1);
    assertThat(rejectedDetails().get(0)).contains("\"stage\":\"transaction\"");
    MvcResult accepted = submit(binding("/players", datasetId), null, "EXISTING", datasetId, first,
        bindings.findById(first).orElseThrow().getVersion());
    assertThat(accepted.getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void missingMappingDoesNotOpenABusinessWrite() throws Exception {
    long datasetsBefore = datasets.count();
    // 漏映射：候选 name 未被任何 mapping 覆盖 → OPENAPI_MAPPING_INCOMPLETE（候选内双向校验的另一侧）
    String incomplete = binding("/players").replace(
        ",{\"logical\":\"name\",\"physical\":\"name\"}", "");
    MvcResult result = submit(incomplete, dataset(gameId, "broken"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(datasets.count()).isEqualTo(datasetsBefore);
    assertThat(rejectedDetails()).anyMatch(detail -> detail.contains("\"stage\":\"submit\"")
        && detail.contains("OPENAPI_MAPPING_INCOMPLETE"));
  }

  /** MAPPING-01：候选外 physical（id→absent）→ OPENAPI_MAPPING_NOT_IN_CANDIDATES。 */
  @Test
  void physicalOutsideCandidatesRejected() throws Exception {
    String outside = binding("/players").replace("\"physical\":\"id\"", "\"physical\":\"absent\"");
    MvcResult result = submit(outside, dataset(gameId, "outside"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(errorCode(result)).isEqualTo("OPENAPI_MAPPING_NOT_IN_CANDIDATES");
  }

  @Test
  void illegalDatasetFieldIsRejectedBeforeMetadata() throws Exception {
    String bad = dataset(gameId, "1bad");
    MvcResult result = submit(binding("/players"), bad, "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    verify(dataAccess, times(0)).fields(anyLong(), anyString(), anyString());
  }

  /** N12/N12a：101 字段、9bad key、null type、重复名——全部在 metadata 前拒绝。 */
  @Test
  void datasetFormMatrixRejectedBeforeMetadata() throws Exception {
    // 9bad key
    int calls = mockingDetails(dataAccess).getInvocations().size();
    assertThat(submit(binding("/players"), dataset(gameId, "9bad"), "CREATE_NEW", null, null, null)
        .getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
    // null type
    calls = mockingDetails(dataAccess).getInvocations().size();
    String nullType = dataset(gameId, "nulltype").replace("\"type\":\"INTEGER\"", "\"type\":null");
    assertThat(submit(binding("/players"), nullType, "CREATE_NEW", null, null, null)
        .getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
    // 重复字段名
    calls = mockingDetails(dataAccess).getInvocations().size();
    String duplicate = dataset(gameId, "dup").replace(
        "\"name\":\"name\",\"type\":\"STRING\",\"nullable\":true}]",
        "\"name\":\"name\",\"type\":\"STRING\",\"nullable\":true},"
            + "{\"name\":\"name\",\"type\":\"STRING\",\"nullable\":true}]");
    assertThat(submit(binding("/players"), duplicate, "CREATE_NEW", null, null, null)
        .getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
    // 101 字段（>100 上限）
    calls = mockingDetails(dataAccess).getInvocations().size();
    StringBuilder fields = new StringBuilder();
    for (int i = 0; i < 101; i++) {
      if (i > 0) fields.append(',');
      fields.append("{\"name\":\"f").append(i).append("\",\"type\":\"STRING\",\"nullable\":true}");
    }
    String overflow = "{\"gameId\":" + gameId + ",\"key\":\"f101\",\"name\":\"F\",\"version\":0,\"fields\":["
        + fields + "]}";
    assertThat(submit(binding("/players"), overflow, "CREATE_NEW", null, null, null)
        .getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
  }

  /** N12a：类型错（dataset 声明与候选/metadata 冲突）→ mapping 阶段拒绝，零业务写入。 */
  @Test
  void typeMismatchRejectedAtMappingStage() throws Exception {
    long before = datasets.count();
    String wrong = dataset(gameId, "typemix").replace("\"name\":\"name\",\"type\":\"STRING\"",
        "\"name\":\"name\",\"type\":\"INTEGER\"");
    MvcResult result = submit(binding("/players"), wrong, "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(datasets.count()).isEqualTo(before);
    assertThat(rejectedDetails()).anyMatch(detail -> detail.contains("\"stage\":\"mapping\""));
  }

  /** N15：operationKey/datasetMode 整体缺失 → 400（传输边界），零 metadata。 */
  @Test
  void missingSelectionFieldsAreNotSelected() throws Exception {
    int calls = mockingDetails(dataAccess).getInvocations().size();
    MockMultipartFile document = new MockMultipartFile("document", "openapi.json", "application/json",
        document().getBytes(StandardCharsets.UTF_8));
    MvcResult result = mvc.perform(multipart(URI)
            .file(document)
            .param("dataSourceId", Long.toString(sourceId))
            .param("dataSourceConfigVersion", Long.toString(sourceVersion))
            .param("binding", binding("/players"))
            .header("Authorization", "Bearer " + admin))
        .andReturn();
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
  }

  @Test
  void operationNotFoundAndMismatchStayDistinct() throws Exception {
    MvcResult missing = submit(binding("/players"), dataset(gameId, "op1"), "CREATE_NEW", null, null, null,
        "GET /missing", null);
    assertThat(errorCode(missing)).isEqualTo("OPENAPI_OPERATION_NOT_FOUND");
    MvcResult mismatch = submit(binding("/players"), dataset(gameId, "op2"), "CREATE_NEW", null, null, null,
        "GET /players", "other-id");
    assertThat(errorCode(mismatch)).isEqualTo("OPENAPI_OPERATION_MISMATCH");
    assertThat(rejectedDetails()).allMatch(detail -> !detail.contains("/players") && !detail.contains("listPlayers"));
  }

  @Test
  void blankOperationIsNotSelected() throws Exception {
    MvcResult result = submit(binding("/players"), dataset(gameId, "op0"), "CREATE_NEW", null, null, null, " ", null);
    assertThat(errorCode(result)).isEqualTo("OPENAPI_OPERATION_NOT_SELECTED");
  }

  @Test
  void concurrentCreateNewAllowsOneWinner() throws Exception {
    String key = "race-" + UUID.randomUUID().toString().substring(0, 6);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    int rejectedBefore = rejectedDetails().size();
    try {
      Future<Integer> first = pool.submit(() -> oneShot(key, start));
      Future<Integer> second = pool.submit(() -> oneShot(key, start));
      start.countDown();
      int wins = (first.get() == 200 ? 1 : 0) + (second.get() == 200 ? 1 : 0);
      assertThat(wins).isEqualTo(1);
      assertThat(datasets.existsByTenantIdAndGameIdAndKey(1L, gameId, key)).isTrue();
      // 失败方：无 binding/成功审计且有失败审计（N16）
      long datasetId = datasets.findByTenantIdAndGameIdOrderByIdAsc(1L, gameId).stream()
          .filter(d -> key.equals(d.getKey())).findFirst().orElseThrow().getId();
      assertThat(bindings.findByTenantIdAndDatasetIdOrderByIdAsc(1L, datasetId)).hasSize(1);
      long submittedForDataset = countSubmittedForDataset(datasetId);
      assertThat(submittedForDataset).isEqualTo(1);
      // 恰一新增失败审计，stage=transaction
      assertThat(rejectedDetails()).hasSize(rejectedBefore + 1);
      assertThat(rejectedDetails().get(0)).contains("\"stage\":\"transaction\"");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void metadataFailureWritesNoDataset() throws Exception {
    when(dataAccess.fields(anyLong(), anyString(), anyString()))
        .thenThrow(new com.gmweb.datasource.ConnectionFailure());
    long before = datasets.count();
    MvcResult result = submit(binding("/players"), dataset(gameId, "net"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(datasets.count()).isEqualTo(before);
    verify(dataAccess, times(1)).fields(anyLong(), anyString(), anyString());
    assertThat(rejectedDetails()).anyMatch(detail -> detail.contains("\"stage\":\"metadata\""));
  }

  /** N20/AUDIT-01：陈旧 configVersion → 409 且恰一失败审计（stage=submit, INVALID_STATE）。 */
  @Test
  void staleConfigVersionHasOneFailureAudit() throws Exception {
    int rejectedBefore = rejectedDetails().size();
    MvcResult result = submit(binding("/players"), dataset(gameId, "ver"), "CREATE_NEW", null, null, null,
        "GET /players", "listPlayers", sourceVersion + 9);
    assertThat(result.getResponse().getStatus()).isEqualTo(409);
    verify(dataAccess, times(0)).fields(anyLong(), anyString(), anyString());
    assertThat(rejectedDetails()).hasSize(rejectedBefore + 1);
    assertThat(rejectedDetails().get(0)).contains("\"stage\":\"submit\"").contains("INVALID_STATE");
  }

  /** AUDIT-01：停用源 409 且恰一失败审计。 */
  @Test
  void disabledSourceHasOneFailureAudit() throws Exception {
    DataSource source = sources.findById(sourceId).orElseThrow();
    source.setEnabled(false);
    sources.save(source);
    int rejectedBefore = rejectedDetails().size();
    MvcResult result = submit(binding("/players"), dataset(gameId, "off"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(409);
    verify(dataAccess, times(0)).fields(anyLong(), anyString(), anyString());
    assertThat(rejectedDetails()).hasSize(rejectedBefore + 1);
    assertThat(rejectedDetails().get(0)).contains("\"stage\":\"submit\"").contains("INVALID_STATE");
  }

  @Test
  void unknownBindingAndCreateNewWithBindingIdAreRejected() throws Exception {
    long datasetId = createdDataset();
    int calls = mockingDetails(dataAccess).getInvocations().size();
    MvcResult missing = submit(binding("/players", datasetId), null, "EXISTING", datasetId, 9_999_999L, 0L);
    assertThat(missing.getResponse().getStatus()).isEqualTo(400);
    MvcResult carried = submit(binding("/players"), dataset(gameId, "carry"), "CREATE_NEW", null, 1L, 0L);
    assertThat(carried.getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
  }

  @Test
  void forgedPreviewPhysicalIsRejected() throws Exception {
    String forged = binding("/players").replace("\"physical\":\"name\"", "\"physical\":\"secretToken\"");
    MvcResult result = submit(forged, dataset(gameId, "forge"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(result.getResponse().getContentAsString()).doesNotContain("secretToken");
  }

  // ---- NETWORK-01：A1/A2/B 的 metadata 恰一次 ----

  @Test
  void metadataReadExactlyOnceAcrossPaths() throws Exception {
    long datasetId = createdDataset();
    // A2：EXISTING 无 bindingId → 新建绑定，恰一次（不含 createdDataset 的既有调用）
    org.mockito.Mockito.clearInvocations(dataAccess);
    MvcResult a2 = submit(binding("/players", datasetId), null, "EXISTING", datasetId, null, null);
    assertThat(a2.getResponse().getStatus()).as(a2.getResponse().getContentAsString()).isEqualTo(200);
    verify(dataAccess, times(1)).fields(anyLong(), anyString(), anyString());
    // A1：EXISTING 更新已有绑定，恰一次（saveBindingWithMetadata 不再二次远端读取）
    long bindingId = bindings.findByTenantIdAndDatasetIdOrderByIdAsc(1L, datasetId).get(0).getId();
    long version = bindings.findById(bindingId).orElseThrow().getVersion();
    org.mockito.Mockito.clearInvocations(dataAccess);
    MvcResult a1 = submit(binding("/players", datasetId), null, "EXISTING", datasetId, bindingId, version);
    assertThat(a1.getResponse().getStatus()).as(a1.getResponse().getContentAsString()).isEqualTo(200);
    verify(dataAccess, times(1)).fields(anyLong(), anyString(), anyString());
    // B：CREATE_NEW，恰一次
    org.mockito.Mockito.clearInvocations(dataAccess);
    MvcResult b = submit(binding("/players"), dataset(gameId, "b-once"), "CREATE_NEW", null, null, null);
    assertThat(b.getResponse().getStatus()).as(b.getResponse().getContentAsString()).isEqualTo(200);
    verify(dataAccess, times(1)).fields(anyLong(), anyString(), anyString());
  }

  // ---- MAPPING-01：候选外 physical 固定拒绝 ----

  @Test
  void additionalForgedPhysicalRejected() throws Exception {
    long before = datasets.count();
    // 保留全部合法候选 id/name，再追加候选外 extra；metadata 同步提供同类型 extra，
    // 若仅依赖共享校验（物理存在且类型匹配）则将通过——必须由候选值域校验拒绝。
    when(dataAccess.fields(anyLong(), anyString(), anyString())).thenReturn(List.of(
        new Field("id", ValueType.INTEGER, false),
        new Field("name", ValueType.STRING, true),
        new Field("extra", ValueType.STRING, true)));
    String forgedBinding = binding("/players").replace(
        "\"mapping\":[{\"logical\":\"id\",\"physical\":\"id\"},{\"logical\":\"name\",\"physical\":\"name\"}]",
        "\"mapping\":[{\"logical\":\"id\",\"physical\":\"id\"},{\"logical\":\"name\",\"physical\":\"name\"},"
            + "{\"logical\":\"extra\",\"physical\":\"extra\"}]");
    String datasetForm = dataset(gameId, "forged").replace(
        "\"name\":\"name\",\"type\":\"STRING\",\"nullable\":true}]",
        "\"name\":\"name\",\"type\":\"STRING\",\"nullable\":true},"
            + "{\"name\":\"extra\",\"type\":\"STRING\",\"nullable\":true}]");
    MvcResult result = submit(forgedBinding, datasetForm, "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(errorCode(result)).isEqualTo("OPENAPI_MAPPING_NOT_IN_CANDIDATES");
    assertThat(datasets.count()).isEqualTo(before);
    assertThat(submittedDetails()).noneMatch(detail -> detail.contains("forged"));
    assertThat(rejectedDetails()).anyMatch(detail -> detail.contains("\"stage\":\"submit\"")
        && detail.contains("OPENAPI_MAPPING_NOT_IN_CANDIDATES"));
  }

  /** MAPPING-01 对照：候选内合法全覆盖仍成功。 */
  @Test
  void legalFullCoverageStillSucceeds() throws Exception {
    MvcResult result = submit(binding("/players"), dataset(gameId, "legal-cover"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
    assertThat(submittedDetails()).anyMatch(detail -> detail.contains("\"bindingAction\":\"CREATE\""));
  }

  // ---- PATH-01：pathParamValues + 最终路径/object 核对 ----

  @Test
  void differentObjectRejectedBeforeMetadata() throws Exception {
    int calls = mockingDetails(dataAccess).getInvocations().size();
    MvcResult result = submit(binding("/unrelated"), dataset(gameId, "obj1"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(errorCode(result)).isEqualTo("OPENAPI_OPERATION_OBJECT_MISMATCH");
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
  }

  @Test
  void templateWithProvidedLiteralCanSubmit() throws Exception {
    // GET /players/{id} + pathParamValues {id:one} + object=/players/one → 200
    MvcResult result = submit(binding("/players/one"), dataset(gameId, "tpl-ok"), "CREATE_NEW", null, null, null,
        "GET /players/{id}", "getPlayer", "{\"id\":\"one\"}", documentWithTemplate());
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
    long datasetId = json.readTree(result.getResponse().getContentAsString()).path("data").path("datasetId").asLong();
    assertThat(bindings.findByTenantIdAndDatasetIdOrderByIdAsc(1L, datasetId))
        .allMatch(b -> bindingDefinition(b).path("object").asText().equals("/players/one"));
  }

  @Test
  void missingTemplateParamRejectedBeforeMetadata() throws Exception {
    int calls = mockingDetails(dataAccess).getInvocations().size();
    MvcResult result = submit(binding("/players/one"), dataset(gameId, "tpl-miss"), "CREATE_NEW", null, null, null,
        "GET /players/{id}", "getPlayer", null, documentWithTemplate());
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(errorCode(result)).isEqualTo("OPENAPI_OPERATION_PATH_PARAM_MISSING");
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
  }

  @Test
  void templateLiteralMismatchingObjectRejectedBeforeMetadata() throws Exception {
    // 模板参数提供但 object 与重算路径脱节（/players/two ≠ /players/one）
    int calls = mockingDetails(dataAccess).getInvocations().size();
    MvcResult result = submit(binding("/players/two"), dataset(gameId, "tpl-bad"), "CREATE_NEW", null, null, null,
        "GET /players/{id}", "getPlayer", "{\"id\":\"one\"}", documentWithTemplate());
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(errorCode(result)).isEqualTo("OPENAPI_OPERATION_OBJECT_MISMATCH");
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
  }

  // ---- INPUT-01：Bean Validation 等价约束与坏 JSON 安全映射 ----

  @Test
  void blankBindingNameRejected() throws Exception {
    long before = datasets.count();
    MvcResult result = submit(binding("/players").replace("\"name\":\"OpenAPI players\"", "\"name\":\" \""),
        dataset(gameId, "blank-name"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(datasets.count()).isEqualTo(before);
    assertThat(rejectedDetails()).anyMatch(detail -> detail.contains("\"stage\":\"submit\""));
  }

  @Test
  void malformedBindingReturnsSafe400() throws Exception {
    long before = datasets.count();
    MvcResult result = submit("{", dataset(gameId, "bad-json"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(400);
    assertThat(result.getResponse().getContentAsString()).doesNotContain("Exception");
    assertThat(datasets.count()).isEqualTo(before);
    assertThat(rejectedDetails()).anyMatch(detail -> detail.contains("\"stage\":\"submit\""));
  }

  @Test
  void illegalPaginationBudgetReturnsSafe400() throws Exception {
    // 分页四预算边界由 DataContract 紧凑构造器承载：非法预算经 record 构造异常映射 400，不 500
    String bad = binding("/players").replace("\"pageSize\":10", "\"pageSize\":-5");
    MvcResult result = submit(bad, dataset(gameId, "bad-budget"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(400);
    assertThat(result.getResponse().getContentAsString()).doesNotContain("Exception");
  }

  @Test
  void overlongBindingObjectRejected() throws Exception {
    MvcResult result = submit(binding("x".repeat(201)), dataset(gameId, "long-obj"), "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
  }

  // ---- AUDIT-01：损坏文档 stage=submit ----

  @Test
  void invalidDocumentUsesSubmitStage() throws Exception {
    MockMultipartFile broken = new MockMultipartFile("document", "openapi.json", "application/json",
        "{\"openapi\":\"3.0.3\",\"paths\":{".getBytes(StandardCharsets.UTF_8));
    MvcResult result = mvc.perform(multipart(URI)
            .file(broken)
            .param("dataSourceId", Long.toString(sourceId))
            .param("dataSourceConfigVersion", Long.toString(sourceVersion))
            .param("operationKey", "GET /players")
            .param("operationId", "listPlayers")
            .param("datasetMode", "CREATE_NEW")
            .param("dataset", dataset(gameId, "baddoc"))
            .param("binding", binding("/players"))
            .header("Authorization", "Bearer " + admin))
        .andReturn();
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(rejectedDetails()).anyMatch(detail -> detail.contains("\"stage\":\"submit\""));
    assertThat(datasets.existsByTenantIdAndGameIdAndKey(1L, gameId, "baddoc")).isFalse();
  }

  // ---- N22：游戏三边界在 metadata 前拒绝且 stage=game ----

  @Test
  void gameBoundariesRejectedBeforeMetadataWithStageGame() throws Exception {
    // 边界一：gameId 不存在
    int calls = mockingDetails(dataAccess).getInvocations().size();
    MvcResult missing = submit(binding("/players"), dataset(9_999_999L, "g-missing"), "CREATE_NEW", null, null, null);
    assertThat(missing.getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
    assertThat(rejectedDetails().get(0)).contains("\"stage\":\"game\"");
    // 边界二：游戏已禁用
    long disabledGame = game("oa-off-" + UUID.randomUUID().toString().substring(0, 6), false);
    calls = mockingDetails(dataAccess).getInvocations().size();
    MvcResult off = submit(binding("/players"), dataset(disabledGame, "g-off"), "CREATE_NEW", null, null, null);
    assertThat(off.getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
    assertThat(rejectedDetails().get(0)).contains("\"stage\":\"game\"");
    // 边界三：跨租户游戏（其他租户存在且启用，但当前操作者租户为 1）
    com.gmweb.model.Tenant otherTenant = new com.gmweb.model.Tenant();
    otherTenant.setTenantKey("oa-tenant-" + UUID.randomUUID().toString().substring(0, 6));
    otherTenant.setName(otherTenant.getTenantKey());
    long otherTenantId = tenantRepository.save(otherTenant).getId();
    Game other = new Game();
    other.setTenantId(otherTenantId);
    other.setGameKey("oa-other-" + UUID.randomUUID().toString().substring(0, 6));
    other.setName(other.getGameKey());
    other.setEnabled(true);
    long otherGame = games.save(other).getId();
    calls = mockingDetails(dataAccess).getInvocations().size();
    MvcResult cross = submit(binding("/players"), dataset(otherGame, "g-cross"), "CREATE_NEW", null, null, null);
    assertThat(cross.getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
    assertThat(rejectedDetails().get(0)).contains("\"stage\":\"game\"");
  }

  // ---- N23：bindingId/bindingVersion 四变体 ----

  @Test
  void bindingIdShapeVariants() throws Exception {
    long datasetId = createdDataset();
    int calls = mockingDetails(dataAccess).getInvocations().size();
    // B + bindingId+version → 400
    assertThat(submit(binding("/players"), dataset(gameId, "v-b"), "CREATE_NEW", null, 1L, 0L)
        .getResponse().getStatus()).isEqualTo(400);
    // B + bindingVersion → 400
    assertThat(submit(binding("/players"), dataset(gameId, "v-b2"), "CREATE_NEW", null, null, 0L)
        .getResponse().getStatus()).isEqualTo(400);
    // A2 + bindingId+version → 400
    assertThat(submit(binding("/players", datasetId), null, "EXISTING", datasetId, 1L, 0L)
        .getResponse().getStatus()).isEqualTo(400);
    // A1 只带 bindingId 缺 bindingVersion → 400
    assertThat(submit(binding("/players", datasetId), null, "EXISTING", datasetId, 1L, null)
        .getResponse().getStatus()).isEqualTo(400);
    assertThat(mockingDetails(dataAccess).getInvocations()).hasSize(calls);
  }

  // ---- N25：operation 定位/身份四变体 ----

  @Test
  void operationIdentityVariants() throws Exception {
    // b：文档未声明 operationId 而请求携带 → MISMATCH
    MvcResult unsolicited = submit(binding("/players"), dataset(gameId, "op3"), "CREATE_NEW", null, null, null,
        "GET /players", "listPlayers", null, documentWithoutOperationId());
    assertThat(errorCode(unsolicited)).isEqualTo("OPENAPI_OPERATION_MISMATCH");
    // c1'：key 无法定位 + 携带 operationId → 仍 NOT_FOUND，operationIdPresent=true
    MvcResult carried = submit(binding("/players"), dataset(gameId, "op4"), "CREATE_NEW", null, null, null,
        "GET /missing", "listPlayers");
    assertThat(errorCode(carried)).isEqualTo("OPENAPI_OPERATION_NOT_FOUND");
    assertThat(rejectedDetails().get(0)).contains("\"operationIdPresent\":true");
    // c0：key 无法定位 + 未携带 → operationIdPresent=false
    submit(binding("/players"), dataset(gameId, "op5"), "CREATE_NEW", null, null, null, "GET /missing", null);
    assertThat(rejectedDetails().get(0)).contains("\"operationIdPresent\":false");
  }

  /** 精确统计指定 datasetId 的成功审计条数（JSON 解析，避免子串误匹配）。 */
  private long countSubmittedForDataset(long datasetId) {
    return submittedDetails().stream().filter(detail -> {
      try {
        return json.readTree(detail).path("datasetId").asLong() == datasetId;
      } catch (Exception e) {
        return false;
      }
    }).count();
  }

  private JsonNode bindingDefinition(com.gmweb.routing.DatasetBinding binding) {    try {
      return json.readTree(binding.getDefinitionJson());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private int oneShot(String key, CountDownLatch start) throws Exception {
    start.await();
    return submit(binding("/players"), dataset(gameId, key), "CREATE_NEW", null, null, null)
        .getResponse().getStatus();
  }

  private long createdDataset() throws Exception {
    MvcResult result = submit(binding("/players"), dataset(gameId, "base-" + UUID.randomUUID().toString().substring(0, 6)),
        "CREATE_NEW", null, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    return json.readTree(result.getResponse().getContentAsString()).path("data").path("datasetId").asLong();
  }

  private long createdBinding(long datasetId, String name) throws Exception {
    String body = binding("/players", datasetId).replace("OpenAPI players", "OpenAPI " + name);
    MvcResult result = submit(body, null, "EXISTING", datasetId, null, null);
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    return json.readTree(result.getResponse().getContentAsString()).path("data").path("id").asLong();
  }

  private MvcResult submit(String binding, String dataset, String mode, Long datasetId, Long bindingId,
                           Long bindingVersion) throws Exception {
    return submit(binding, dataset, mode, datasetId, bindingId, bindingVersion, "GET /players", "listPlayers");
  }

  private MvcResult submit(String binding, String dataset, String mode, Long datasetId, Long bindingId,
                           Long bindingVersion, String operationKey, String operationId) throws Exception {
    return submit(binding, dataset, mode, datasetId, bindingId, bindingVersion, operationKey, operationId,
        sourceVersion, document(), null);
  }

  private MvcResult submit(String binding, String dataset, String mode, Long datasetId, Long bindingId,
                           Long bindingVersion, String operationKey, String operationId, String pathParams)
      throws Exception {
    return submit(binding, dataset, mode, datasetId, bindingId, bindingVersion, operationKey, operationId,
        sourceVersion, document(), pathParams);
  }

  private MvcResult submit(String binding, String dataset, String mode, Long datasetId, Long bindingId,
                           Long bindingVersion, String operationKey, String operationId, String pathParams,
                           String documentOverride) throws Exception {
    return submit(binding, dataset, mode, datasetId, bindingId, bindingVersion, operationKey, operationId,
        sourceVersion, documentOverride, pathParams);
  }

  private MvcResult submit(String binding, String dataset, String mode, Long datasetId, Long bindingId,
                           Long bindingVersion, String operationKey, String operationId, long version)
      throws Exception {
    return submit(binding, dataset, mode, datasetId, bindingId, bindingVersion, operationKey, operationId,
        version, document(), null);
  }

  private MvcResult submit(String binding, String dataset, String mode, Long datasetId, Long bindingId,
                           Long bindingVersion, String operationKey, String operationId, long version,
      String documentOverride, String pathParams) throws Exception {
    MockMultipartFile document = new MockMultipartFile("document", "openapi.json", "application/json",
        documentOverride.getBytes(StandardCharsets.UTF_8));
    MockHttpServletRequestBuilder request = multipart(URI)
        .file(document)
        .param("dataSourceId", Long.toString(sourceId))
        .param("dataSourceConfigVersion", Long.toString(version))
        .param("operationKey", operationKey)
        .param("datasetMode", mode)
        .param("binding", binding)
        .header("Authorization", "Bearer " + admin);
    if (operationId != null) request.param("operationId", operationId);
    if (pathParams != null) request.param("pathParamValues", pathParams);
    if (dataset != null) request.param("dataset", dataset);
    if (datasetId != null) request.param("datasetId", Long.toString(datasetId));
    if (bindingId != null) request.param("bindingId", Long.toString(bindingId));
    if (bindingVersion != null) request.param("bindingVersion", Long.toString(bindingVersion));
    return mvc.perform(request).andReturn();
  }

  private String errorCode(MvcResult result) throws Exception {
    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    return json.readTree(result.getResponse().getContentAsString())
        .path("error").path("fields").path("errors").get(0).path("code").asText();
  }

  private List<String> rejectedDetails() {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_REJECTED".equals(row.getAction()))
        .map(row -> row.getDetail() == null ? "" : row.getDetail())
        .toList();
  }

  private List<String> submittedDetails() {
    return audits.findByTenantIdOrderByCreatedAtDesc(1L).stream()
        .filter(row -> "OPENAPI_IMPORT_SUBMITTED".equals(row.getAction()))
        .map(row -> row.getDetail() == null ? "" : row.getDetail())
        .toList();
  }

  private String login(String name) throws Exception {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("openapi-test-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    user.setEnabled(true);
    users.save(user);
    String body = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("username", name, "password", "openapi-test-password"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data").path("token").asText();
  }

  private long game(String key) {
    return game(key, true);
  }

  private long game(String key, boolean enabled) {
    Game game = new Game();
    game.setTenantId(1L);
    game.setGameKey(key);
    game.setName(key);
    game.setEnabled(enabled);
    return games.save(game).getId();
  }

  private long remote(String name) {
    RemoteConnection remote = new RemoteConnection();
    remote.setName(name);
    remote.setTenantId(1L);
    remote.setBaseUrl("https://example.test");
    remote.setEnabled(true);
    return remotes.save(remote).getId();
  }

  private long httpSource(String name, long remoteId) throws Exception {
    ConnectionSettings settings = new ConnectionSettings(
        ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, remoteId, 5);
    String body = mvc.perform(post("/api/data-platform/connections")
            .header("Authorization", "Bearer " + admin)
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(new ConnectionForm(name, "openapi submit", settings, "", true, 0))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data").path("id").asLong();
  }

  private String dataset(long game, String key) {
    return """
        {"gameId":%d,"key":"%s","name":"Players","version":0,"fields":[
          {"name":"id","type":"INTEGER","nullable":false},
          {"name":"name","type":"STRING","nullable":true}]}
        """.formatted(game, key);
  }

  private String binding(String object) {
    return binding(object, 1L);
  }

  private String binding(String object, long datasetId) {
    return """
        {"datasetId":%d,"dataSourceId":%d,"name":"OpenAPI players","namespace":"","object":"%s",
         "mapping":[{"logical":"id","physical":"id"},{"logical":"name","physical":"name"}],
         "fixedFilters":[],"scopeColumns":[],"distribution":"DEDICATED_OBJECT","enabled":true,"version":0,
         "httpPagination":{"itemsField":"items","hasNextField":"has_next","pageParam":"page",
           "pageSizeParam":"page_size","pageSize":10,"maxRequests":100,"maxRows":1000,
           "maxBytes":1048576,"maxDurationMs":60000}}
        """.formatted(datasetId, sourceId, object);
  }

  private static String document() {
    return "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{\"/players\":{\"get\":{"
        + "\"operationId\":\"listPlayers\",\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{"
        + "\"application/json\":{\"schema\":{\"type\":\"object\",\"properties\":{"
        + "\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{"
        + "\"id\":{\"type\":\"integer\"},\"name\":{\"type\":\"string\"}}}},"
        + "\"has_next\":{\"type\":\"boolean\"}}}}}}}}}}}";
  }

  /** PATH-01 模板变体：GET /players/{id}（operationId=getPlayer）。 */
  private static String documentWithTemplate() {
    return "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"T\",\"version\":\"1\"},\"paths\":{"
        + "\"/players/{id}\":{\"get\":{\"operationId\":\"getPlayer\",\"responses\":{\"200\":{"
        + "\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\","
        + "\"properties\":{\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{"
        + "\"id\":{\"type\":\"integer\"},\"name\":{\"type\":\"string\"}}}},"
        + "\"has_next\":{\"type\":\"boolean\"}}}}}}}}}}}";
  }

  /** N25 变体 b：文档未声明 operationId。 */
  private static String documentWithoutOperationId() {
    return document().replace("\"operationId\":\"listPlayers\",", "");
  }
}
