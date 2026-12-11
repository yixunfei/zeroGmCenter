package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.questions.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * P-2 待决期限配置后的最小 H2 执行验证（H20-ADMISSION-WIRING-TX-EVIDENCE-01）：
 * pending-ttl-seconds 配置为 3600 时，受理写入 DB 时钟 now+3600 的截止值——非 NULL 且
 * 向未来，行内审批状态/指纹一致，QUEUED/REQUIRED 两审计齐备。默认 NULL 对照由
 * {@link ExportAdmissionWiringTest}（未配置 TTL 的上下文）保持。数据库方言另一侧的
 * MySQL DATE_ADD 执行验证在 {@code ExportAdmissionMysqlTest}（GM_PLATFORM_MYSQL 门控）。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:export-admission-ttl-d02;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=500", "app.data-platform.export.daily-rows=600",
    "app.data-platform.export.max-bytes=4096",
    "app.platform.export.approval.pending-ttl-seconds=3600"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ExportAdmissionPendingTtlH2Test {
  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.data-platform.export.directory", () -> "target/export-admission-ttl-d02");
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired DatasetJobRepository jobs;
  @MockBean DatasetQueryPlanner planner;
  @MockBean DatasetStreamFactory factory;

  String admin;
  long game, dataset, question;
  final PreviewRequest definition =
      new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);

  @BeforeEach
  void setup() throws Exception {
    jobs.deleteAll();
    jdbc.update("delete from audit_logs");
    admin = login();
    Game project = new Game();
    project.setTenantId(1L);
    project.setGameKey(UUID.randomUUID().toString());
    project.setName("AdmissionTtl");
    game = games.save(project).getId();
    dataset =
        call(
                post("/api/data-platform/datasets"),
                new DatasetForm(game, "players", "Players", List.of(new Field("name", ValueType.STRING, false)), 0),
                admin,
                200)
            .path("id")
            .asLong();
    when(planner.prepare(eq(dataset), any()))
        .thenReturn(
            new DatasetQueryPlanner.Prepared(
                new DatasetView(
                    dataset, game, "players", "Players",
                    List.of(new Field("name", ValueType.STRING, false)), 0),
                null,
                null,
                new PreviewPlan(
                    dataset,
                    "Players",
                    "MYSQL",
                    "Default",
                    definition.context(),
                    20,
                    1000000,
                    10,
                    0,
                    "PREVIEW_ONLY",
                    new ExecutionStamp(dataset, 1, 1, 1, Map.of("dataset", 0L)),
                    List.of())));
    question =
        call(
                post("/api/data-platform/questions"),
                new QuestionContract.Form("Players", "", dataset, definition, QuestionContract.Visibility.PRIVATE, null, 0),
                admin,
                200)
            .path("id")
            .asLong();
    when(factory.open(eq(dataset), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Runnable guard = invocation.getArgument(3);
              guard.run();
              return org.mockito.Mockito.mock(DatasetStream.class);
            });
  }

  @Test
  void configuredTtlWritesRealDeadlineForwardOfNow() throws Exception {
    Instant before = Instant.now();
    long id =
        call(
                post("/api/data-platform/questions/" + question + "/exports"),
                Map.of("version", 0, "requestKey", UUID.randomUUID().toString()),
                admin,
                200)
            .path("id")
            .asLong();
    var row = jdbc.queryForMap("select * from dataset_execution_jobs where id=?", id);
    Object deadline = row.get("PENDING_EXPIRES_AT");
    assertThat(deadline).as("P-2 配置后截止值非NULL").isNotNull();
    Instant expires = ((java.sql.Timestamp) deadline).toInstant();
    assertThat(Duration.between(Instant.now(), expires))
        .as("截止值由DB时钟now+3600写出，正向且接近配置")
        .isGreaterThan(Duration.ofSeconds(3300))
        .isLessThan(Duration.ofSeconds(3900));
    assertThat(expires).isAfter(before);
    assertThat(row.get("STATUS")).isEqualTo("QUEUED");
    assertThat(row.get("APPROVAL_STATE")).isEqualTo("PENDING");
    assertThat((String) row.get("APPROVAL_FINGERPRINT")).hasSize(64);
    assertThat(jdbc.queryForObject(
            "select count(*) from audit_logs where action='DATASET_EXPORT_QUEUED' and target=?",
            Long.class,
            Long.toString(id)))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject(
            "select count(*) from audit_logs where action='EXPORT_APPROVAL_REQUIRED' and target=?",
            Long.class,
            Long.toString(id)))
        .isEqualTo(1);
  }

  // ---- 断言与工具 ----

  private String login() throws Exception {
    String username = "admission-ttl-" + UUID.randomUUID();
    User user = new User();
    user.setUsername(username);
    user.setPassword(encoder.encode("admission-test-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    users.save(user);
    return call(
            post("/api/auth/login"),
            Map.of("username", username, "password", "admission-test-password"),
            null,
            200)
        .path("token")
        .asText();
  }

  private JsonNode call(
      MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andReturn().getResponse();
    assertThat(response.getStatus())
        .as("HTTP status; safe response: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
