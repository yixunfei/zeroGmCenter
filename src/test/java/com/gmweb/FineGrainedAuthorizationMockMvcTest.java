package com.gmweb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.User;
import com.gmweb.repo.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import java.util.Map;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc
class FineGrainedAuthorizationMockMvcTest {
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired PasswordEncoder encoder; @Autowired UserRepository users; @Autowired AuditLogRepository audits;
  @BeforeEach void reset(){audits.deleteAll();users.deleteAll();save("admin","ADMIN");save("operator","OPERATOR");save("viewer","VIEWER");save("approver","APPROVER");}
  @Test void rolesAreEnforcedByPermissionNotOnlyRoleUrl() throws Exception {String admin=login("admin"),operator=login("operator"),viewer=login("viewer"),approver=login("approver");
    mvc.perform(get("/api/analytics/overview").header("Authorization",bearer(viewer))).andExpect(status().isOk());
    mvc.perform(post("/api/admin/config/page-definitions").header("Authorization",bearer(operator)).contentType(MediaType.APPLICATION_JSON).content("{}" )).andExpect(status().isForbidden());
    mvc.perform(post("/api/admin/config/page-definitions/999/canary").param("revision","1").param("percent","10").header("Authorization",bearer(operator))).andExpect(status().isForbidden());
    mvc.perform(post("/api/admin/config/page-definitions/999/canary").param("revision","1").param("percent","10").header("Authorization",bearer(viewer))).andExpect(status().isForbidden());
    mvc.perform(get("/api/admin/config/page-definitions").header("Authorization",bearer(approver))).andExpect(status().isForbidden());
    mvc.perform(get("/api/admin/config/page-definitions").header("Authorization",bearer(admin))).andExpect(status().isOk());
  }
  @Test void unauthenticatedAndInvalidPermissionCannotReadSensitiveEndpoints() throws Exception {mvc.perform(get("/api/audit-logs")).andExpect(status().isUnauthorized());mvc.perform(get("/api/admin/config/secret-references")).andExpect(status().isUnauthorized());}
  @Test void currentUserReceivesThePermissionsActuallyEnforcedByTheBackend() throws Exception {
    mvc.perform(get("/api/auth/me").header("Authorization",bearer(login("operator"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.permissions", org.hamcrest.Matchers.hasItem("export:request")))
        .andExpect(jsonPath("$.data.permissions", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem("redeem:approve"))));
    mvc.perform(get("/api/auth/me").header("Authorization",bearer(login("approver"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.permissions", org.hamcrest.Matchers.hasItem("redeem:approve")));
  }
  private void save(String n,String r){User u=new User();u.setUsername(n);u.setPassword(encoder.encode("secret"));u.setRole(r);u.setTenantId(1L);u.setEnabled(true);users.save(u);}
  private String login(String n){try{String out=mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("username",n,"password","secret")))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();return json.readTree(out).path("data").path("token").asText();}catch(Exception e){throw new RuntimeException(e);}}
  private String bearer(String token){return "Bearer "+token;}
}
