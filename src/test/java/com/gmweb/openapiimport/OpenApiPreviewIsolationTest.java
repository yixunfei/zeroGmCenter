package com.gmweb.openapiimport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

/**
 * H03-OPENAPI-PREVIEW-ISOLATION-01 定向：同一 OpenApiImportService 实例（含共享
 * OpenApiSchemaMapper/OpenApiPaginationAdvisor 协作者）上两个租户文档的 preview 并发调用。
 * CyclicBarrier/CountDownLatch 只用于门控两调用的交错时序（同步起跑与先后交错），
 * 不注入任何跨请求结果；既有缺陷（实例级共享候选/递归栈 clear/add/copy 串扰，
 * V01 probe-results.json 已记录历史红灯：租户 A 返回 [tenantBField,tenantAField]）
 * 修复后每个调用独立拥有全部遍历状态。顺序对照：先 A 后 B 顺序调用结果与交错一致。
 * 纯内存单元级（mock 审计协作者），零网络/零持久化；executor/ThreadLocal 全部清理。
 */
class OpenApiPreviewIsolationTest {

  private final ObjectMapper json = new ObjectMapper();

  /** 租户 A 文档：行数组 items<object{aField, aEnum, aNullable, aRequired}> + 外壳 has_next。 */
  private String tenantADocument() {
    return rowDocument("aField", "aEnum", "a1", "a2");
  }

  /** 租户 B 文档：仅 bField 独有字段集，与 A 无交集。 */
  private String tenantBDocument() {
    return rowDocument("bField", "bEnum", "b1", "b2");
  }

  private String rowDocument(String field, String enumField, String e1, String e2) {
    return """
        {
          "openapi": "3.0.3",
          "info": {"title": "T", "version": "1"},
          "paths": {
            "/things": {
              "get": {
                "responses": {
                  "200": {
                    "description": "ok",
                    "content": {
                      "application/json": {
                        "schema": {"type": "object", "properties": {
                          "items": {"type": "array", "items": {
                            "type": "object",
                            "required": ["%s"],
                            "properties": {
                              "%s": {"type": "string"},
                              "%s": {"type": "string", "enum": ["%s", "%s"]},
                              "sharedNullable": {"type": "string", "nullable": true}
                            }}},
                          "has_next": {"type": "boolean"}}}
                      }
                    }
                  }
                }
              }
            }
          }
        }
        """.formatted(field, field, enumField, e1, e2);
  }

  private OpenApiImportService service(OpenApiImportAudit audit) {
    return new OpenApiImportService(OpenApiParseLimits.defaults(), audit, json);
  }

  private OpenApiPreviewContract.OpenApiPreviewResponse preview(OpenApiImportService service,
      String document, String operator) throws Exception {
    return service.preview(new MockMultipartFile("document", "doc.json", "application/json",
        document.getBytes(StandardCharsets.UTF_8)), 7L, 3L, "GET /things", null, null, null, operator);
  }

  /** 完整候选/enum/nullable/missing 各自独立断言（两租户结果形状同构、内容互斥）。 */
  private void assertTenant(JsonNode tree, String ownField, String e1, String e2) {
    JsonNode candidates = tree.path("mappingCandidates");
    List<String> physicals = new ArrayList<>();
    candidates.forEach(c -> physicals.add(c.path("physical").asText()));
    // 完整候选：ownField、enum 字段、sharedNullable——绝无另一租户字段混入
    assertThat(physicals).containsExactlyInAnyOrder(ownField,
        ownField.charAt(0) + "Enum", "sharedNullable");
    JsonNode enumField = field(candidates, ownField.charAt(0) + "Enum");
    assertThat(enumField.path("enumValues").get(0).asText()).isEqualTo(e1);
    assertThat(enumField.path("enumValues").get(1).asText()).isEqualTo(e2);
    assertThat(enumField.path("enumValueCount").asInt()).isEqualTo(2);
    assertThat(field(candidates, "sharedNullable").path("nullable").asBoolean()).isTrue();
    assertThat(field(candidates, ownField).path("nullable").asBoolean()).isFalse();
    assertThat(tree.path("status").asText()).isEqualTo("MAPPING_PENDING");
    List<String> missing = new ArrayList<>();
    tree.path("missing").forEach(m -> missing.add(m.path("kind").asText()));
    assertThat(missing).contains("MAPPING", "PAGINATION_SLOT");
    // 行映射候选绝不含外壳字段
    assertThat(physicals).doesNotContain("has_next", "items");
  }

  private JsonNode tree(OpenApiPreviewContract.OpenApiPreviewResponse response) {
    return json.valueToTree(response);
  }

  private JsonNode field(JsonNode candidates, String physical) {
    for (JsonNode candidate : candidates) {
      if (physical.equals(candidate.path("physical").asText())) {
        return candidate;
      }
    }
    throw new AssertionError("missing candidate " + physical);
  }

  @Test
  void concurrentTenantsOnSharedServiceNeverCrossContaminate() throws Exception {
    OpenApiImportAudit audit = mock(OpenApiImportAudit.class);
    OpenApiImportService service = service(audit); // 同一 service 实例：两个租户共享
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      // 交错：barrier 同步起跑，两调用在解析/行定位/映射/建议各阶段自然交错推进
      CountDownLatch start = new CountDownLatch(1);
      Future<OpenApiPreviewContract.OpenApiPreviewResponse> a = executor.submit(() -> {
        start.await();
        return preview(service, tenantADocument(), "tenant-a-operator");
      });
      Future<OpenApiPreviewContract.OpenApiPreviewResponse> b = executor.submit(() -> {
        start.await();
        return preview(service, tenantBDocument(), "tenant-b-operator");
      });
      start.countDown();
      assertTenant(tree(a.get(30, TimeUnit.SECONDS)), "aField", "a1", "a2");
      assertTenant(tree(b.get(30, TimeUnit.SECONDS)), "bField", "b1", "b2");

      // 顺序对照：先 A 后 B（顺序调用同一实例）结果与交错一致
      assertTenant(tree(preview(service, tenantADocument(), "tenant-a-operator")), "aField", "a1", "a2");
      assertTenant(tree(preview(service, tenantBDocument(), "tenant-b-operator")), "bField", "b1", "b2");

      // 成功零审计：mock 审计协作者零交互
      verifyNoInteractions(audit);
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void repeatedInterleavedRoundsRemainStable() throws Exception {
    // 多轮交错（时序门控重复），验证候选稳定可重现且无残留状态累积
    OpenApiImportService service = service(mock(OpenApiImportAudit.class));
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 5; round++) {
        CountDownLatch start = new CountDownLatch(1);
        Future<OpenApiPreviewContract.OpenApiPreviewResponse> a = executor.submit(() -> {
          start.await();
          return preview(service, tenantADocument(), "tenant-a-operator");
        });
        Future<OpenApiPreviewContract.OpenApiPreviewResponse> b = executor.submit(() -> {
          start.await();
          return preview(service, tenantBDocument(), "tenant-b-operator");
        });
        start.countDown();
        JsonNode firstA = tree(a.get(30, TimeUnit.SECONDS));
        JsonNode firstB = tree(b.get(30, TimeUnit.SECONDS));
        JsonNode secondA = tree(preview(service, tenantADocument(), "tenant-a-operator"));
        assertThat(firstA.path("mappingCandidates").toString())
            .isEqualTo(secondA.path("mappingCandidates").toString());
        assertThat(firstB.path("mappingCandidates").toString())
            .isNotEqualTo(firstA.path("mappingCandidates").toString());
      }
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }
}
