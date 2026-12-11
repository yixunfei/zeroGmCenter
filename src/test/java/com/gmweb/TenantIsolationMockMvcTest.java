package com.gmweb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc
class TenantIsolationMockMvcTest {
  @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { r.add("app.dynamic-api.allow-private", () -> "true"); }
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users; @Autowired TenantRepository tenants; @Autowired TenantMemberRepository members;
  @Autowired MailRepository mails; @Autowired AuditLogRepository audits;

  @BeforeEach void reset() { audits.deleteAll(); mails.deleteAll(); members.deleteAll(); users.deleteAll(); }
  private long tenantId() { return tenants.findByTenantKey("default").orElseThrow().getId(); }
  @Test void loginBindsTenantAndHeaderCannotSwitchIt() throws Exception {
    User u=new User(); u.setUsername("tenant-admin"); u.setPassword(encoder.encode("secret")); u.setRole("ADMIN"); u.setTenantId(1L); users.save(u);
    String body=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username","tenant-admin","password","secret","tenantKey","default")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    String token=json.readTree(body).path("data").path("token").asText(); assertThat(token).isNotBlank();
    mvc.perform(get("/api/operations/mails").header("Authorization","Bearer "+token).header("X-Tenant","999")).andExpect(status().isForbidden());
    mvc.perform(get("/api/operations/mails").header("Authorization","Bearer "+token).header("X-Tenant","1")).andExpect(status().isOk());
  }

  @Test void tenantIdIsStoredOnCreatedOperationAndAudit() throws Exception {
    User u=new User(); u.setUsername("operator"); u.setPassword(encoder.encode("secret")); u.setRole("OPERATOR"); u.setTenantId(1L); users.save(u);
    String token=login("operator");
    mvc.perform(post("/api/operations/mails").header("Authorization","Bearer "+token).header("Idempotency-Key","tenant-mail").contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"tenant scoped\",\"content\":\"ok\"}")) .andExpect(status().isOk());
    assertThat(mails.findAll()).allMatch(x -> x.getTenantId().equals(1L));
    assertThat(audits.findAll()).allMatch(x -> x.getTenantId().equals(1L));
  }
  private String login(String username) throws Exception { String out=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username",username,"password","secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(); return json.readTree(out).path("data").path("token").asText(); }
}
