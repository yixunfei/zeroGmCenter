package com.gmweb.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.User;
import com.gmweb.model.OperationTask;
import com.gmweb.platform.EnvSecretResolver;
import com.gmweb.repo.UserRepository;
import com.gmweb.repo.MfaRecoveryCodeRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.security.JwtService;
import com.gmweb.service.RefreshSessionService;
import jakarta.servlet.http.Cookie;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = "app.worker.scheduling.enabled=false")
@AutoConfigureMockMvc
class MfaSignInTest {
  private static final String PASSWORD = "Drill!mfa-fixture-8";
  private static final String SEED = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
  @Autowired MockMvc mvc;
  @Autowired UserRepository users;
  @Autowired MfaRecoveryCodeRepository recoveryCodes;
  @Autowired OperationTaskRepository commands;
  @Autowired PasswordEncoder passwords;
  @Autowired ObjectMapper mapper;
  @Autowired JwtService jwt;
  @Autowired RefreshSessionService sessions;
  @SpyBean EnvSecretResolver secrets;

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
  void refreshKeepsTheSameSecondForSubsecondProof() throws Exception {
    User user = createAdmin();
    Instant proof = Instant.ofEpochSecond(Instant.now().getEpochSecond() - 10, 750_000_000);
    var session = sessions.create(user, proof);
    String issued = jwt.issue(user, session.mfaVerifiedAt());
    var refreshed = mvc.perform(post("/api/auth/refresh").cookie(new Cookie("refresh_token", session.refreshToken())))
        .andExpect(status().isOk()).andReturn().getResponse();
    assertThat(session.mfaVerifiedAt()).isEqualTo(Instant.ofEpochSecond(proof.getEpochSecond()));
    assertThat(jwt.claims(token(refreshed)).get("mfaAt")).isEqualTo(jwt.claims(issued).get("mfaAt"));
  }

  @Test
  void confirmedMfaRevokesOldSessionsAndAcceptsEachTimeStepOnlyOnce() throws Exception {
    doReturn(SEED).when(secrets).resolve(anyString());
    String username = createAdmin().getUsername();

    var original = login(username, null).andExpect(status().isOk()).andReturn().getResponse();
    String originalAccess = token(original);
    Cookie originalRefresh = original.getCookie("refresh_token");
    assertThat(originalRefresh).isNotNull();
    mvc.perform(post("/api/security/mfa/enroll").header("Authorization", bearer(originalAccess)))
        .andExpect(status().isOk());
    long step = Instant.now().getEpochSecond() / 30;
    mvc.perform(post("/api/security/mfa/confirm").header("Authorization", bearer(originalAccess))
            .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("code", code(step)))))
        .andExpect(status().isOk());
    mvc.perform(get("/api/auth/me").header("Authorization", bearer(originalAccess))).andExpect(status().isUnauthorized());
    mvc.perform(post("/api/auth/refresh").cookie(originalRefresh)).andExpect(status().isUnauthorized());
    var challenge = login(username, null).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("MFA_REQUIRED"))
        .andReturn().getResponse();
    assertThat(challenge.getCookie("refresh_token")).isNull();
    login(username, code(step)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("MFA_INVALID"));

    String next = code(step + 1);
    var pool = Executors.newFixedThreadPool(2);
    var barrier = new CyclicBarrier(2);
    try {
      Callable<MockHttpServletResponse> tryLogin = () -> {
        barrier.await(10, TimeUnit.SECONDS);
        return login(username, next).andReturn().getResponse();
      };
      var left = pool.submit(tryLogin);
      var right = pool.submit(tryLogin);
      var responses = List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
      assertThat(responses.stream().map(MockHttpServletResponse::getStatus).toList()).containsExactlyInAnyOrder(200, 401);
      var accepted = responses.stream().filter(response -> response.getStatus() == 200).findFirst().orElseThrow();
      String access = token(accepted);
      Object mfProof = jwt.claims(access).get("mfaAt");
      assertThat(mfProof).isInstanceOf(Number.class);
      mvc.perform(get("/api/auth/me").header("Authorization", bearer(access))).andExpect(status().isOk());
      mvc.perform(post("/api/security/mfa/disable").header("Authorization", bearer(access))
          .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isBadRequest());
      var refreshed = mvc.perform(post("/api/auth/refresh").cookie(accepted.getCookie("refresh_token")))
          .andExpect(status().isOk()).andReturn().getResponse();
      assertThat(jwt.claims(token(refreshed)).get("mfaAt")).isEqualTo(mfProof);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void recoveryCodesRequireFreshProofAndCanOnlyBeUsedOnce() throws Exception {
    doReturn(SEED).when(secrets).resolve(anyString());
    User user = createAdmin();
    String username = user.getUsername();
    String access = token(login(username, null).andExpect(status().isOk()).andReturn().getResponse());
    mvc.perform(post("/api/security/mfa/enroll").header("Authorization", bearer(access))).andExpect(status().isOk());
    long step = Instant.now().getEpochSecond() / 30;
    mvc.perform(post("/api/security/mfa/confirm").header("Authorization", bearer(access))
        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("code", code(step)))))
        .andExpect(status().isOk());
    String confirmed = jwt.issue(users.findById(user.getId()).orElseThrow(), Instant.now());
    mvc.perform(post("/api/security/mfa/recovery-codes").header("Authorization", bearer(confirmed))
        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("code", code(step)))))
        .andExpect(status().isBadRequest());
    var response = mvc.perform(post("/api/security/mfa/recovery-codes").header("Authorization", bearer(confirmed))
        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("code", code(step + 1)))))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
        .andReturn().getResponse();
    var issued = mapper.readTree(response.getContentAsString()).path("data").path("codes");
    assertThat(issued.size()).isEqualTo(8);
    String first = issued.get(0).asText();
    assertThat(first).matches("R-[a-zA-Z0-9_-]{22}");
    assertThat(recoveryCodes.findAll().stream().filter(entry -> entry.getUserId() == user.getId()).map(entry -> entry.getCodeHash()).toList())
        .hasSize(8).allMatch(hash -> hash.matches("[a-f0-9]{64}"));
    login(username, first).andExpect(status().isOk());
    login(username, first).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("MFA_INVALID"));
    assertThat(recoveryCodes.countByTenantIdAndUserIdAndConsumedAtIsNullAndRevokedAtIsNull(1L, user.getId())).isEqualTo(7);
  }

  @Test
  void staleProofBlocksSensitiveApprovalUntilTheSameUserReverifies() throws Exception {
    doReturn(SEED).when(secrets).resolve(anyString());
    User user = createAdmin();
    String username = user.getUsername();
    String access = token(login(username, null).andExpect(status().isOk()).andReturn().getResponse());
    mvc.perform(post("/api/security/mfa/enroll").header("Authorization", bearer(access))).andExpect(status().isOk());
    long step = Instant.now().getEpochSecond() / 30;
    mvc.perform(post("/api/security/mfa/confirm").header("Authorization", bearer(access))
        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("code", code(step)))))
        .andExpect(status().isOk());
    String stale = jwt.issue(users.findById(user.getId()).orElseThrow(), Instant.now().minusSeconds(320));
    var task = new OperationTask();
    task.setTenantId(1L);
    task.setOperatorName("approval-fixture-issuer");
    task.setOperationKind("mfa-fixture");
    task.setCommandKey("mfa-fixture");
    task.setOperationId("fixture-" + UUID.randomUUID());
    task.setStatus(OperationTask.PENDING_APPROVAL);
    long taskId = commands.saveAndFlush(task).getId();

    mvc.perform(get("/api/auth/me").header("Authorization", bearer(stale))).andExpect(status().isOk());
    mvc.perform(post("/api/commands/" + taskId + "/approve").header("Authorization", bearer(stale)))
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("MFA_STEP_UP_REQUIRED"));
    assertThat(commands.findById(taskId).orElseThrow().getStatus()).isEqualTo(OperationTask.PENDING_APPROVAL);
    String body = mapper.writeValueAsString(Map.of("code", code(step + 1)));
    var renewed = mvc.perform(post("/api/auth/mfa/reverify").header("Authorization", bearer(stale))
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn().getResponse();
    mvc.perform(post("/api/auth/mfa/reverify").header("Authorization", bearer(stale)).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("MFA_INVALID"));
    mvc.perform(post("/api/commands/" + taskId + "/approve").header("Authorization", bearer(token(renewed))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("QUEUED"));
  }

  private User createAdmin() {
    var user = new User();
    user.setUsername("mfa-" + UUID.randomUUID());
    user.setTenantId(1L);
    user.setRole("ADMIN");
    user.setPassword(passwords.encode(PASSWORD));
    return users.saveAndFlush(user);
  }

  private ResultActions login(String username, String code) throws Exception {
    var body = code == null ? Map.of("username", username, "password", PASSWORD)
        : Map.of("username", username, "password", PASSWORD, "mfaCode", code);
    return mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)));
  }

  private String token(MockHttpServletResponse response) throws Exception {
    return mapper.readTree(response.getContentAsString()).path("data").path("token").asText();
  }

  private static String bearer(String token) { return "Bearer " + token; }

  private static String code(long step) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA1");
    mac.init(new SecretKeySpec("12345678901234567890".getBytes(StandardCharsets.US_ASCII), "HmacSHA1"));
    byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
    int offset = hash[hash.length - 1] & 15;
    int value = ByteBuffer.wrap(hash, offset, 4).getInt() & Integer.MAX_VALUE;
    return String.format(Locale.ROOT, "%06d", value % 1_000_000);
  }
}
