package com.gmweb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.User;
import com.gmweb.repo.*;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class OperationsMockMvcE2ETest {
  static MockWebServer mail = server(), redeem = server(), announcement = server(), zone = server(), mutation = server();
  static MockWebServer server(){return new MockWebServer();}
  @DynamicPropertySource static void remoteProperties(DynamicPropertyRegistry r){r.add("app.dynamic-api.allow-private",()->"true");r.add("remote.mail-url",()->url(mail));r.add("remote.redeem-url",()->url(redeem));r.add("remote.announcement-url",()->url(announcement));r.add("remote.zone-url",()->url(zone));r.add("remote.mutation-url",()->url(mutation));r.add("remote.signing-secret",()->"e2e-secret");r.add("remote.retry-count",()->"0");}
  static String url(MockWebServer s){try{return s.url("/gateway").toString();}catch(Exception e){throw new IllegalStateException(e);}}
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder; @Autowired UserRepository users; @Autowired MailRepository mails; @Autowired AnnouncementRepository announcements; @Autowired RedeemCodeRepository codes; @Autowired ZoneRepository zones; @Autowired AuditLogRepository audits;
  @BeforeAll static void start() throws Exception {for(var s:List.of(mail,redeem,announcement,zone,mutation))s.start();}
  @AfterAll static void stop() throws Exception {for(var s:List.of(mail,redeem,announcement,zone,mutation))s.shutdown();}
  @BeforeEach void seed(){audits.deleteAll();mails.deleteAll();announcements.deleteAll();codes.deleteAll();zones.deleteAll();users.deleteAll();User u=new User();u.setUsername("operator");u.setPassword(encoder.encode("secret"));u.setRole("OPERATOR");u.setEnabled(true);users.save(u);}
  String token() throws Exception {String b=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"operator\",\"password\":\"secret\"}" )).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(b).path("data").path("token").asText();}
  void ok(MockWebServer s){s.enqueue(new MockResponse().setResponseCode(200).setBody("{\"accepted\":true}").addHeader("Content-Type","application/json"));}
  @Test void nonApprovalOperationsCallRealGatewaysAndPersist() throws Exception {
    String t=token(); for(var s:List.of(redeem,announcement,zone))ok(s);
    mvc.perform(post("/api/operations/redeem-codes").header("Authorization","Bearer "+t).header("Idempotency-Key","e-code").contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"C\"}" )).andExpect(status().isOk());
    mvc.perform(post("/api/operations/announcements").header("Authorization","Bearer "+t).header("Idempotency-Key","e-ann").contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"A\"}" )).andExpect(status().isOk());
    mvc.perform(post("/api/operations/regions").header("Authorization","Bearer "+t).header("Idempotency-Key","e-zone").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Z\",\"region\":\"EU\"}" )).andExpect(status().isOk());
    for(var s:List.of(redeem,announcement,zone)){var q=s.takeRequest();assertThat(q.getMethod()).isEqualTo("POST");assertThat(q.getBody().readUtf8()).contains("{");assertThat(q.getHeader("X-Signature")).isNotBlank();assertThat(q.getHeader("X-Idempotency-Key")).isNotBlank();}
    assertThat(mails.count()).isZero();assertThat(codes.count()).isEqualTo(1);assertThat(announcements.count()).isEqualTo(1);assertThat(zones.count()).isEqualTo(1);
  }
  @Test void remoteFailureMarksMailFailedAndAuditsThroughMockMvc() throws Exception {
    redeem.enqueue(new MockResponse().setResponseCode(503).setBody("unavailable")); String t=token();
    mvc.perform(post("/api/operations/redeem-codes").header("Authorization","Bearer "+t).header("Idempotency-Key","failed-code").contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"FAIL\"}" )).andExpect(status().isOk());
    assertThat(codes.findAll().get(0).getStatus()).isEqualTo("FAILED"); assertThat(audits.findAll().stream().anyMatch(x->x.getAction().contains("REMOTE_FAILED"))).isTrue(); var q=redeem.takeRequest();assertThat(q.getHeader("X-Signature")).isNotBlank();assertThat(q.getHeader("X-Idempotency-Key")).isNotBlank();
  }

  @Test void structuredMessagesUseTheSameTextInPreviewDraftScheduleAndDispatch() throws Exception {
    String authorization = "Bearer " + token();
    var blocks = List.of(Map.of("type", "HEADING", "text", "版本说明"),
        Map.of("type", "PARAGRAPH", "text", "第一行\r\n第二行"), Map.of("type", "BULLET", "text", "登录领取"));
    Map<String, Object> payload = new LinkedHashMap<>(Map.of("title", "运营通知", "contentBlocks", blocks));
    String rendered = "版本说明\n\n第一行\n第二行\n\n• 登录领取";
    String request = json.writeValueAsString(payload);
    for (String kind : List.of("mails", "announcements"))
      mvc.perform(post("/api/operations/" + kind + "/preview").header("Authorization", authorization)
              .contentType(MediaType.APPLICATION_JSON).content(request))
          .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(true))
          .andExpect(jsonPath("$.data.normalizedBody.content").value(rendered))
          .andExpect(jsonPath("$.data.normalizedBody.contentBlocks").doesNotExist());
    mvc.perform(post("/api/operations/mails/drafts").header("Authorization", authorization)
            .contentType(MediaType.APPLICATION_JSON).content(request))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.content").value(rendered));
    mvc.perform(post("/api/operations/mails/preview").header("Authorization", authorization)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(
                Map.of("title", "运营通知", "content", "同时提供两份正文", "contentBlocks", blocks))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(false));

    payload.put("confirm", true);
    ok(announcement);
    mvc.perform(post("/api/operations/announcements").header("Authorization", authorization)
            .header("Idempotency-Key", "structured-announcement").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(payload))).andExpect(status().isOk());
    var sent = announcement.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS);
    assertThat(sent).isNotNull();
    var content = json.readTree(sent.getBody().readUtf8());
    assertThat(content.path("content").asText()).isEqualTo(rendered);
    assertThat(content.has("contentBlocks")).isFalse();
    assertThat(announcements.findAll()).extracting(com.gmweb.model.Announcement::getContent).containsExactly(rendered);

    int calls = mail.getRequestCount();
    payload.put("scheduledAt", java.time.Instant.now().plusSeconds(3600).toString());
    mvc.perform(post("/api/operations/mails").header("Authorization", authorization)
            .header("Idempotency-Key", "structured-scheduled-mail").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(payload)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SCHEDULED"));
    var scheduled = mails.findAll().stream().filter(item -> "SCHEDULED".equals(item.getStatus())).findFirst().orElseThrow();
    assertThat(scheduled.getContent()).isEqualTo(rendered);
    var scheduledBody = json.readTree(scheduled.getRequestPayload());
    assertThat(scheduledBody.path("content").asText()).isEqualTo(rendered);
    assertThat(scheduledBody.has("contentBlocks")).isFalse();
    assertThat(mail.getRequestCount()).isEqualTo(calls);
  }

  @Test void localMailTimeIsPreviewedAndStoredAsTheSameUtcInstant() throws Exception {
    String authorization = "Bearer " + token();
    var instant = java.time.Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
    var timezone = java.time.ZoneId.of("Asia/Shanghai");
    String local = java.time.LocalDateTime.ofInstant(instant, timezone).toString();
    byte[] payload = json.writeValueAsBytes(Map.of("title", "定时邮件", "content", "保留计划时间",
        "timezone", timezone.toString(), "scheduledLocalAt", local, "confirm", true));
    mvc.perform(post("/api/operations/mails/preview").header("Authorization", authorization)
            .contentType(MediaType.APPLICATION_JSON).content(payload))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(true))
        .andExpect(jsonPath("$.data.normalizedBody.scheduledAt").value(instant.toString()));
    mvc.perform(post("/api/operations/mails/drafts").header("Authorization", authorization)
            .contentType(MediaType.APPLICATION_JSON).content(payload))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.scheduledAt").value(instant.toString()));
    int calls = mail.getRequestCount();
    mvc.perform(post("/api/operations/mails").header("Authorization", authorization).header("Idempotency-Key", "local-mail-time")
            .contentType(MediaType.APPLICATION_JSON).content(payload))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SCHEDULED"));
    var scheduled = mails.findAll().stream().filter(item -> "SCHEDULED".equals(item.getStatus())).findFirst().orElseThrow();
    assertThat(scheduled.getScheduledAt()).isEqualTo(instant);
    assertThat(scheduled.getTimezone()).isEqualTo(timezone.toString());
    assertThat(json.readTree(scheduled.getRequestPayload()).path("scheduledAt").asText()).isEqualTo(instant.toString());
    assertThat(json.readTree(scheduled.getRequestPayload()).has("scheduledLocalAt")).isFalse();
    assertThat(mail.getRequestCount()).isEqualTo(calls);
  }

  @Test void confirmedScopedMailRequiresExplicitTargetsAndPreservesPlayerIdentifiers() throws Exception {
    String authorization = "Bearer " + token();
    Map<String, Object> payload = new LinkedHashMap<>(Map.of("title", "Scoped mail", "content", "Test recipient",
        "targetScope", "PLAYER", "confirm", true));
    int before = mail.getRequestCount();
    mvc.perform(post("/api/operations/mails/preview").header("Authorization", authorization)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(false))
        .andExpect(jsonPath("$.data.targetCount").value(0));
    mvc.perform(post("/api/operations/mails").header("Authorization", authorization)
            .header("Idempotency-Key", "mail-empty-players").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(payload))).andExpect(status().isBadRequest());
    payload.put("playerIds", List.of("42", 42));
    mvc.perform(post("/api/operations/mails/preview").header("Authorization", authorization)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(false));
    payload.put("targetScope", "REGION");
    mvc.perform(post("/api/operations/mails/preview").header("Authorization", authorization)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(false));
    assertThat(mail.getRequestCount()).isEqualTo(before);

    var ids = List.of("0009007199254740995", "other-player");
    payload.put("targetScope", "PLAYER");
    payload.put("playerIds", ids);
    mvc.perform(post("/api/operations/mails/preview").header("Authorization", authorization)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.valid").value(true))
        .andExpect(jsonPath("$.data.targetCount").value(2));
    ok(mail);
    mvc.perform(post("/api/operations/mails").header("Authorization", authorization)
            .header("Idempotency-Key", "mail-exact-players").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(payload))).andExpect(status().isOk());
    var sent = mail.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS);
    assertThat(sent).isNotNull();
    assertThat(json.readTree(sent.getBody().readUtf8()).path("playerIds")).isEqualTo(json.valueToTree(ids));
    assertThat(mail.getRequestCount()).isEqualTo(before + 1);
  }
}
