package com.gmweb.openapiimport;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.repo.UserRepository;
import com.gmweb.model.User;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 真实嵌入式容器（随机端口）上的 multipart 传输边界（N3 端点面）：MockMvc 无法证明真实
 * 容器上传边界，本类以真实 servlet multipart 解析验证——配置限额（64KiB）先于容器上限
 * 生效并给出 OPENAPI_INPUT_TOO_LARGE；超过容器上限的请求被局部映射为 400 VALIDATION_ERROR
 * 而非 500；正常文档经真实容器可 PARSED。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=jdbc:h2:mem:openapiParseTransport;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false",
    "openapi.import.max-bytes=65536"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpenApiParseTransportTest {

  @Autowired TestRestTemplate http;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired PasswordEncoder encoder;

  private String token;

  @BeforeAll
  void login() {
    String name = "oa-transport-" + UUID.randomUUID().toString().substring(0, 8);
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("openapi-transport-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    user.setEnabled(true);
    users.save(user);
    ResponseEntity<String> response = http.postForEntity("/api/auth/login",
        jsonBody(Map.of("username", name, "password", "openapi-transport-password")), String.class);
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    try {
      token = json.readTree(response.getBody()).path("data").path("token").asText();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    assertThat(token).isNotBlank();
  }

  @Test
  void configuredLimitRejectsBeforeContainerBoundaryWithoutDigest() throws Exception {
    byte[] oversized = new byte[65536 + 1]; // 超配置 64KiB，但低于容器 9MB 上限
    java.util.Arrays.fill(oversized, (byte) 'a');
    ResponseEntity<String> response = postParse(oversized);
    assertThat(response.getStatusCode().value()).isEqualTo(400);
    JsonNode envelope = json.readTree(response.getBody());
    assertThat(envelope.path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    JsonNode fields = envelope.path("error").path("fields");
    assertThat(fields.path("status").asText()).isEqualTo("FAILED");
    assertThat(fields.path("errors").get(0).path("code").asText()).isEqualTo("OPENAPI_INPUT_TOO_LARGE");
    assertThat(fields.path("errors").get(0).path("limit").asInt()).isEqualTo(65536);
    assertThat(fields.has("documentSha256")).isFalse();
  }

  @Test
  void servletMultipartCeilingIsMappedToValidated400Not500() throws Exception {
    byte[] beyondContainer = new byte[9 * 1024 * 1024 + 512 * 1024]; // > max-file-size=9MB, < max-request-size=10MB
    ResponseEntity<String> response = postParse(beyondContainer);
    assertThat(response.getStatusCode().value()).isEqualTo(400);
    JsonNode envelope = json.readTree(response.getBody());
    assertThat(envelope.path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    // V01 FAILURE-01：真实容器超限同样给出 FAILED 结构化载荷
    assertThat(envelope.path("error").path("fields").path("status").asText()).isEqualTo("FAILED");
    assertThat(envelope.path("error").path("fields").path("errors").get(0).path("code").asText())
        .isEqualTo("VALIDATION_ERROR");
    assertThat(response.getBody()).doesNotContain("INTERNAL_ERROR");
  }

  @Test
  void missingDocumentPartIsMappedToValidated400() throws Exception {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.parseMediaType(
        "multipart/form-data; boundary=gmweb-oa-transport-boundary"));
    headers.setBearerAuth(token);
    byte[] body = "--gmweb-oa-transport-boundary--\r\n".getBytes(StandardCharsets.UTF_8);
    ResponseEntity<String> response = http.postForEntity("/api/data-platform/openapi/parse",
        new HttpEntity<>(body, headers), String.class);
    assertThat(response.getStatusCode().value()).isEqualTo(400);
    JsonNode envelope = json.readTree(response.getBody());
    assertThat(envelope.path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    // V01 FAILURE-01：缺 part 也返回 FAILED/errors 结构；无完整文档摘要可省
    JsonNode fields = envelope.path("error").path("fields");
    assertThat(fields.path("status").asText()).isEqualTo("FAILED");
    assertThat(fields.path("errors").get(0).path("code").asText()).isEqualTo("VALIDATION_ERROR");
    assertThat(fields.has("documentSha256")).isFalse();
    assertThat(envelope.path("traceId").asText()).isNotBlank();
  }

  /** V01 FAILURE-01：dataSourceId 参数转换失败统一为 400 + FAILED/errors 结构化载荷。 */
  @Test
  void nonNumericDataSourceIdReturnsStructuredFailedEnvelope() throws Exception {
    String document = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "paths": {"/players": {"get": {"responses": {"200": {"description": "ok"}}}}}}
        """;
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    org.springframework.util.LinkedMultiValueMap<String, Object> parts = new org.springframework.util.LinkedMultiValueMap<>();
    parts.add("document", new org.springframework.core.io.ByteArrayResource(
        document.getBytes(StandardCharsets.UTF_8)) {
      @Override
      public String getFilename() {
        return "document.json";
      }
    });
    parts.add("dataSourceId", "abc");
    ResponseEntity<String> response = http.postForEntity("/api/data-platform/openapi/parse",
        new HttpEntity<>(parts, headers), String.class);
    assertThat(response.getStatusCode().value()).isEqualTo(400);
    JsonNode envelope = json.readTree(response.getBody());
    assertThat(envelope.path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    JsonNode fields = envelope.path("error").path("fields");
    assertThat(fields.path("status").asText()).isEqualTo("FAILED");
    assertThat(fields.path("errors").get(0).path("code").asText()).isEqualTo("VALIDATION_ERROR");
  }

  @Test
  void normalDocumentParsesThroughRealContainer() throws Exception {
    String document = """
        {"openapi": "3.0.3", "info": {"title": "T", "version": "1"},
         "paths": {"/players": {"get": {"responses": {"200": {"description": "ok"}}}}}}
        """;
    ResponseEntity<String> response = postParse(document.getBytes(StandardCharsets.UTF_8));
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    JsonNode envelope = json.readTree(response.getBody());
    assertThat(envelope.path("data").path("status").asText()).isEqualTo("PARSED");
    assertThat(envelope.path("data").path("documentBytes").asInt())
        .isEqualTo(document.getBytes(StandardCharsets.UTF_8).length);
  }

  /**
   * 固定 boundary 的原始 multipart 字节：请求体带 Content-Length（非 chunked），
   * 让真实 Tomcat 在拒绝后仍可排空请求体并把映射后的 400 返回给客户端。
   */
  private ResponseEntity<String> postParse(byte[] document) {
    String boundary = "gmweb-oa-transport-boundary";
    byte[] head = ("--" + boundary + "\r\n"
        + "Content-Disposition: form-data; name=\"document\"; filename=\"document.json\"\r\n"
        + "Content-Type: application/json\r\n\r\n").getBytes(StandardCharsets.UTF_8);
    byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
    byte[] body = new byte[head.length + document.length + tail.length];
    System.arraycopy(head, 0, body, 0, head.length);
    System.arraycopy(document, 0, body, head.length, document.length);
    System.arraycopy(tail, 0, body, head.length + document.length, tail.length);
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.parseMediaType("multipart/form-data; boundary=" + boundary));
    headers.setBearerAuth(token);
    return http.postForEntity("/api/data-platform/openapi/parse",
        new HttpEntity<>(body, headers), String.class);
  }

  private HttpEntity<Map<String, String>> jsonBody(Map<String, String> body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    return new HttpEntity<>(body, headers);
  }
}
