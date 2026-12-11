package com.gmweb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.User;
import com.gmweb.repo.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@AutoConfigureMockMvc
class GmWebIntegrationTest {
  @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { r.add("app.dynamic-api.allow-private", () -> "true"); }
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users; @Autowired MailRepository mails; @Autowired AnnouncementRepository announcements;
  @Autowired RedeemCodeRepository codes; @Autowired ZoneRepository zones; @Autowired AuditLogRepository audits;

  @BeforeEach void seed() {
    audits.deleteAll(); mails.deleteAll(); announcements.deleteAll(); codes.deleteAll(); zones.deleteAll(); users.deleteAll();
    for (String[] row : new String[][]{{"admin","ADMIN"},{"operator","OPERATOR"},{"viewer","VIEWER"}}) {
      User u = new User(); u.setUsername(row[0]); u.setRole(row[1]); u.setPassword(encoder.encode("secret")); u.setEnabled(true); users.save(u);
    }
  }

  private String token(String username) throws Exception {
    String body = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content("{\"username\":\""+username+"\",\"password\":\"secret\"}"))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data").path("token").asText();
  }

  @Test void loginBearerAndOperationsPersistWithAuditAndDashboard() throws Exception {
    String token = token("operator");
    mvc.perform(get("/api/players")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/players").header("Authorization","Bearer "+token)).andExpect(status().isOk());
    mvc.perform(post("/api/operations/mails").header("Authorization","Bearer "+token).header("Idempotency-Key","mail-1")
        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Compensation\",\"targetScope\":\"ALL\",\"content\":\"Thanks\"}"))
        .andExpect(status().isOk());
    mvc.perform(post("/api/operations/announcements").header("Authorization","Bearer "+token).header("Idempotency-Key","notice-1")
        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Maintenance\",\"content\":\"Tonight\",\"region\":\"ALL\"}"))
        .andExpect(status().isOk());
    mvc.perform(post("/api/operations/redeem-codes").header("Authorization","Bearer "+token).header("Idempotency-Key","code-1")
        .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"WELCOME\",\"batchName\":\"new\",\"reward\":\"gold\"}"))
        .andExpect(status().isOk());
    mvc.perform(post("/api/operations/regions").header("Authorization","Bearer "+token).header("Idempotency-Key","zone-1")
        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"asia-1\",\"region\":\"APAC\"}"))
        .andExpect(status().isOk());
    mvc.perform(post("/api/operations/data-mutations").header("Authorization","Bearer "+token).header("Idempotency-Key","mutation-1")
        .contentType(MediaType.APPLICATION_JSON).content("{\"mutationType\":\"SET_PLAYER_STATUS\",\"reason\":\"test\",\"targetPlayerIds\":[1],\"payload\":{\"status\":\"ACTIVE\"},\"confirm\":true}"))
        .andExpect(status().isOk());
    assertThat(mails.count()).isEqualTo(1); assertThat(announcements.count()).isEqualTo(1);
    assertThat(codes.count()).isEqualTo(1); assertThat(zones.count()).isEqualTo(1); assertThat(audits.count()).isEqualTo(5);
    mvc.perform(get("/api/audit-logs").header("Authorization","Bearer "+token)).andExpect(status().isOk());
    mvc.perform(get("/api/dashboard/summary").header("Authorization","Bearer "+token))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.mails").value(1)).andExpect(jsonPath("$.data.auditLogs").value(5));
  }

  @Test void viewerCannotUseOperationsButAdminCan() throws Exception {
    String viewer = token("viewer");
    mvc.perform(get("/api/operations/mails").header("Authorization","Bearer "+viewer)).andExpect(status().isForbidden());
    mvc.perform(get("/api/operations/mails").header("Authorization","Bearer "+token("admin"))).andExpect(status().isOk());
  }

  @Test void exportApprovalDeepLinkServesTheSpaShell() throws Exception {
    mvc.perform(get("/export-approvals"))
        .andExpect(status().isOk())
        .andExpect(forwardedUrl("/index.html"));
  }
}
