package com.gmweb.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Game;
import com.gmweb.model.MemberRoleAssignment;
import com.gmweb.model.ResourceScope;
import com.gmweb.model.TenantMember;
import com.gmweb.model.User;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.MemberRoleAssignmentRepository;
import com.gmweb.repo.ResourceScopeRepository;
import com.gmweb.repo.RoleRepository;
import com.gmweb.repo.TenantMemberRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.service.PageAttachmentService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

@SpringBootTest(properties = {
    "app.worker.scheduling.enabled=false",
    "app.page-attachments.max-bytes=64",
    "app.page-attachments.max-active-per-user=2"
})
@AutoConfigureMockMvc
class PageAttachmentTest {
  private static final String ROOT = "/api/page-attachments";
  private static final String PASSWORD = "Fixture!File-24";

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper mapper;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired TenantMemberRepository members;
  @Autowired MemberRoleAssignmentRepository assignments;
  @Autowired ResourceScopeRepository scopes;
  @Autowired RoleRepository roles;
  @Autowired PasswordEncoder passwords;
  @Autowired JdbcTemplate jdbc;
  @Autowired PageAttachmentService attachments;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    String path = System.getenv("GM_PLATFORM_MYSQL");
    if (path == null || path.isBlank()) return;
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(path)));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    properties.add("spring.datasource.url", () -> descriptor.path("url").asText());
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @Test
  void savesAndDownloadsTextOnlyToItsOwnerInTheSameScope() throws Exception {
    String owner = token("ADMIN"), peer = token("ADMIN");
    long game = createGame(), otherGame = createGame();
    byte[] text = "配置说明\n两行".getBytes(StandardCharsets.UTF_8);
    var result = mvc.perform(upload(owner, "../说明.txt", text).header("X-Game", game))
        .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
        .andReturn().getResponse();
    var saved = mapper.readTree(result.getContentAsByteArray()).path("data");
    String id = saved.path("id").asText();
    assertThat(saved.path("filename").asText()).isEqualTo("说明.txt");
    assertThat(saved.path("bytes").asInt()).isEqualTo(text.length);
    assertThat(saved.path("sha256").asText()).matches("[0-9a-f]{64}");
    mvc.perform(get(ROOT + "/" + id + "/content").header("Authorization", bearer(peer)).header("X-Game", game))
        .andExpect(status().isNotFound());
    mvc.perform(get(ROOT + "/" + id + "/content").header("Authorization", bearer(owner)).header("X-Game", otherGame))
        .andExpect(status().isNotFound());
    mvc.perform(get(ROOT + "/" + id + "/content").header("Authorization", bearer(owner)))
        .andExpect(status().isNotFound());
    mvc.perform(get(ROOT + "/" + id + "/content").header("Authorization", bearer(owner)).header("X-Game", game))
        .andExpect(status().isOk()).andExpect(content().bytes(text))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment")));
    mvc.perform(delete(ROOT + "/" + id).header("Authorization", bearer(peer)).header("X-Game", game))
        .andExpect(status().isNotFound());
    mvc.perform(delete(ROOT + "/" + id).header("Authorization", bearer(owner)).header("X-Game", game))
        .andExpect(status().isNoContent());
    mvc.perform(get(ROOT + "/" + id + "/content").header("Authorization", bearer(owner)).header("X-Game", game))
        .andExpect(status().isNotFound());
  }

  @Test
  void rejectsUnsupportedFilesAndPurgesOnlyExpiredRows() throws Exception {
    String owner = token("ADMIN"), viewer = token("VIEWER");
    mvc.perform(upload(viewer, "note.txt", new byte[] {65})).andExpect(status().isForbidden());
    mvc.perform(upload(owner, "note.js", new byte[] {65})).andExpect(status().isBadRequest());
    mvc.perform(upload(owner, "large.txt", new byte[65])).andExpect(status().isBadRequest());
    mvc.perform(upload(owner, "binary.txt", new byte[] {65, 0})).andExpect(status().isBadRequest());
    mvc.perform(upload(owner, "invalid.txt", new byte[] {(byte) 0xC3, 0x28})).andExpect(status().isBadRequest());
    String expired = create(owner, "expired.txt");
    String current = create(owner, "current.txt");
    jdbc.update("UPDATE page_attachments SET expires_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(5)), expired);
    mvc.perform(get(ROOT + "/" + expired + "/content").header("Authorization", bearer(owner)))
        .andExpect(status().isNotFound());
    attachments.removeExpired();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM page_attachments WHERE id=?", Long.class, expired)).isZero();
    mvc.perform(get(ROOT + "/" + current + "/content").header("Authorization", bearer(owner)))
        .andExpect(status().isOk());
  }

  @Test
  void concurrentUploadsCannotExceedTheOwnerLimit() throws Exception {
    String owner = token("ADMIN");
    var pool = Executors.newFixedThreadPool(3);
    var gate = new CyclicBarrier(3);
    try {
      List<Future<Integer>> requests = new ArrayList<>();
      for (int index = 0; index < 3; index++) {
        requests.add(pool.submit(() -> {
          gate.await(10, TimeUnit.SECONDS);
          return mvc.perform(upload(owner, "concurrent.txt", new byte[] {65})).andReturn().getResponse().getStatus();
        }));
      }
      List<Integer> statusCodes = new ArrayList<>();
      for (var request : requests) statusCodes.add(request.get(20, TimeUnit.SECONDS));
      assertThat(statusCodes).containsExactlyInAnyOrder(201, 201, 409);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void retainsSharedEvidenceUntilTheLastPendingTaskAndChecksApprovalScope() throws Exception {
    long game = createGame(), otherGame = createGame();
    String admin = token("ADMIN"), owner = token("OPERATOR"), viewer = token("VIEWER");
    String approver = scopedApprover(game), unrelated = scopedApprover(otherGame);
    String command = command(admin, Map.of("type", "string", "x-gmweb-attachment", true, "x-review", true));
    byte[] text = "待审说明\n内容保持原样".getBytes(StandardCharsets.UTF_8);
    var file = attachment(owner, game, text);
    String uuid = file.path("id").asText();
    mvc.perform(commandRequest(admin, command + "/preview", game, uuid)).andExpect(status().isBadRequest());
    mvc.perform(commandRequest(owner, command + "/preview", otherGame, uuid)).andExpect(status().isBadRequest());
    mvc.perform(commandRequest(owner, command + "/preview", game, uuid))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(true));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_tasks WHERE command_key=?", Long.class, command)).isZero();
    mvc.perform(commandRequest(admin, command, game, uuid)).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_tasks WHERE command_key=?", Long.class, command)).isZero();

    String requestKey = UUID.randomUUID().toString();
    long first = submit(owner, game, command, uuid, requestKey).path("id").asLong();
    long second = submit(owner, game, command, uuid, UUID.randomUUID().toString()).path("id").asLong();
    assertThat(first).isPositive().isNotEqualTo(second);
    String firstFiles = "/api/commands/" + first + "/attachments";
    String raw = firstFiles + "/note/content";
    expire(uuid);
    String spare = attachment(owner, game, new byte[] {65}).path("id").asText();
    mvc.perform(upload(owner, "over-limit.txt", new byte[] {65}).header("X-Game", game))
        .andExpect(status().isConflict());
    mvc.perform(delete(ROOT + "/" + spare).header("Authorization", bearer(owner)).header("X-Game", game))
        .andExpect(status().isNoContent());
    assertThat(submit(owner, game, command, uuid, requestKey).path("id").asLong()).isEqualTo(first);
    mvc.perform(commandRequest(owner, command, game, uuid)).andExpect(status().isBadRequest());
    attachments.removeExpired();
    mvc.perform(get(raw).header("Authorization", bearer(approver)))
        .andExpect(status().isOk()).andExpect(content().bytes(text)).andExpect(header().string("Cache-Control", "no-store"));
    mvc.perform(get(raw).header("Authorization", bearer(owner))).andExpect(status().isOk()).andExpect(content().bytes(text));
    mvc.perform(get(raw).header("Authorization", bearer(viewer))).andExpect(status().isForbidden());
    mvc.perform(get(raw).header("Authorization", bearer(unrelated))).andExpect(status().isForbidden());
    mvc.perform(get(raw).header("Authorization", bearer(admin)).header("X-Game", otherGame)).andExpect(status().isForbidden());
    mvc.perform(get(firstFiles).header("Authorization", bearer(viewer))).andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].downloadAvailable").value(false));
    mvc.perform(delete(ROOT + "/" + uuid).header("Authorization", bearer(owner)).header("X-Game", game))
        .andExpect(status().isConflict());

    mvc.perform(post("/api/commands/" + first + "/approve").header("Authorization", bearer(approver)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("QUEUED"));
    mvc.perform(get(raw).header("Authorization", bearer(approver))).andExpect(status().isForbidden());
    attachments.removeExpired();
    mvc.perform(get("/api/commands/" + second + "/attachments/note/content").header("Authorization", bearer(approver)))
        .andExpect(status().isOk()).andExpect(content().bytes(text));
    mvc.perform(post("/api/commands/" + second + "/reject").header("Authorization", bearer(approver)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CANCELLED"));
    attachments.removeExpired();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM page_attachments WHERE id=?", Long.class, uuid)).isZero();
    mvc.perform(get(firstFiles).header("Authorization", bearer(approver))).andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].filename").value("evidence.txt"))
        .andExpect(jsonPath("$.data[0].downloadAvailable").value(false));
    assertThat(jdbc.queryForObject("SELECT sha256 FROM command_task_attachments WHERE task_id=? AND field_name='note'",
        String.class, first)).isEqualTo(file.path("sha256").asText());
  }

  @Test
  void serializesFileDeletionWithSubmissionAndKeepsEvidenceAfterUploaderDeletion() throws Exception {
    long game = createGame();
    String admin = token("ADMIN"), command = command(admin, Map.of("type", "string", "x-gmweb-attachment", true));
    User uploader = newUser("OPERATOR");
    String owner = login(uploader);
    byte[] bytes = new byte[] {97, 10};
    String uuid = attachment(owner, game, bytes).path("id").asText();
    var pool = Executors.newFixedThreadPool(2);
    var gate = new CyclicBarrier(2);
    try {
      var deleteResult = pool.submit(() -> {
        gate.await(10, TimeUnit.SECONDS);
        return mvc.perform(delete(ROOT + "/" + uuid).header("Authorization", bearer(owner)).header("X-Game", game))
            .andReturn().getResponse().getStatus();
      });
      var submitResult = pool.submit(() -> {
        gate.await(10, TimeUnit.SECONDS);
        return mvc.perform(commandRequest(owner, command, game, uuid)).andReturn().getResponse().getStatus();
      });
      int submitted = submitResult.get(20, TimeUnit.SECONDS);
      int removed = deleteResult.get(20, TimeUnit.SECONDS);
      if (submitted == 202) assertThat(removed).isEqualTo(409);
      else {
        assertThat(submitted).isEqualTo(400);
        assertThat(removed).isEqualTo(204);
      }
    } finally {
      pool.shutdownNow();
    }
    String held = attachment(owner, game, bytes).path("id").asText();
    long task = submit(owner, game, command, held, UUID.randomUUID().toString()).path("id").asLong();
    expire(held);
    users.deleteById(uploader.getId());
    attachments.removeExpired();
    mvc.perform(get("/api/commands/" + task + "/attachments/note/content").header("Authorization", bearer(admin)))
        .andExpect(status().isOk()).andExpect(content().bytes(bytes));
    for (long pending : jdbc.queryForList("SELECT id FROM operation_tasks WHERE command_key=? AND status='PENDING_APPROVAL'",
        Long.class, command))
      mvc.perform(post("/api/commands/" + pending + "/reject").header("Authorization", bearer(admin)))
          .andExpect(status().isOk());
    expire(uuid);
    attachments.removeExpired();
  }

  @Test
  void definitionsRejectInvalidAttachmentDeclarations() throws Exception {
    String admin = token("ADMIN");
    for (var field : List.of(Map.of("type", "integer", "x-gmweb-attachment", true),
        Map.of("type", "string", "x-gmweb-attachment", "true"),
        Map.of("type", "string", "x-gmweb-attachment", true, "default", UUID.randomUUID().toString()))) {
      mvc.perform(definition(admin, "invalid-attachment-" + UUID.randomUUID(), field)).andExpect(status().isBadRequest());
    }
  }

  private JsonNode attachment(String owner, long game, byte[] bytes) throws Exception {
    var result = mvc.perform(upload(owner, "evidence.txt", bytes).header("X-Game", game))
        .andExpect(status().isCreated()).andReturn().getResponse();
    return mapper.readTree(result.getContentAsByteArray()).path("data");
  }

  private void expire(String uuid) {
    jdbc.update("UPDATE page_attachments SET expires_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(10)), uuid);
  }

  private String command(String admin, Map<String, Object> field) throws Exception {
    String command = "attach-" + UUID.randomUUID();
    mvc.perform(definition(admin, command, field)).andExpect(status().isOk());
    return command;
  }

  private MockHttpServletRequestBuilder definition(
      String admin, String command, Map<String, ?> field) throws Exception {
    return post("/api/commands/definitions").header("Authorization", bearer(admin)).contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsBytes(Map.of("commandKey", command, "executorKind", "OPERATION", "approvalRequired", true,
            "targetSpec", Map.of("kind", "ZONE"), "inputSchema", Map.of("type", "object",
                "properties", Map.of("note", field), "required", List.of("note")))));
  }

  private MockHttpServletRequestBuilder commandRequest(
      String actor, String path, long game, String uuid) throws Exception {
    return post("/api/commands/" + path).header("Authorization", bearer(actor)).header("X-Game", game)
        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsBytes(Map.of("note", uuid)));
  }

  private JsonNode submit(String owner, long game, String command, String uuid, String key) throws Exception {
    var result = mvc.perform(post("/api/commands/" + command).header("Authorization", bearer(owner)).header("X-Game", game)
        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsBytes(Map.of("note", uuid))))
        .andExpect(status().isAccepted()).andReturn().getResponse();
    return mapper.readTree(result.getContentAsByteArray()).path("data");
  }

  private String scopedApprover(long game) throws Exception {
    User user = newUser("APPROVER");
    var scope = new ResourceScope();
    scope.setTenantId(1L);
    scope.setScopeType("GAME");
    scope.setScopeKey(Long.toString(game));
    var member = new TenantMember();
    member.setTenantId(1L);
    member.setUserId(user.getId());
    member.setRole("APPROVER");
    var assignment = new MemberRoleAssignment();
    assignment.setTenantMemberId(members.save(member).getId());
    assignment.setScopeId(scopes.save(scope).getId());
    assignment.setRoleId(roles.findByRoleKeyAndTenantIdIsNull("APPROVER").orElseThrow().getId());
    assignments.save(assignment);
    return login(user);
  }

  private long createGame() {
    var game = new Game();
    game.setTenantId(1L);
    game.setGameKey("attachment-" + UUID.randomUUID());
    game.setName("Attachment fixture");
    return games.save(game).getId();
  }

  private String token(String role) throws Exception {
    return login(newUser(role));
  }

  private User newUser(String role) {
    var user = new User();
    user.setTenantId(1L);
    user.setUsername("attach-" + UUID.randomUUID());
    user.setEnabled(true);
    user.setRole(role);
    user.setPassword(passwords.encode(PASSWORD));
    return users.save(user);
  }

  private String login(User user) throws Exception {
    var response = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsBytes(Map.of("username", user.getUsername(), "password", PASSWORD))))
        .andExpect(status().isOk()).andReturn().getResponse();
    return mapper.readTree(response.getContentAsString()).path("data").path("token").asText();
  }

  private String create(String token, String filename) throws Exception {
    var result = mvc.perform(upload(token, filename, new byte[] {65})).andExpect(status().isCreated()).andReturn().getResponse();
    return mapper.readTree(result.getContentAsString()).path("data").path("id").asText();
  }

  private static MockMultipartHttpServletRequestBuilder upload(String token, String name, byte[] data) {
    var request = multipart(ROOT).file(new MockMultipartFile("file", name, "text/plain", data));
    request.header("Authorization", bearer(token));
    return request;
  }

  private static String bearer(String token) {
    return "Bearer " + token;
  }
}
