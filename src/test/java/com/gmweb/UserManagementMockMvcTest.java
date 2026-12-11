package com.gmweb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.User;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.repo.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@AutoConfigureMockMvc
class UserManagementMockMvcTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired AuditLogRepository audits;
  @Autowired PasswordEncoder encoder;

  @Autowired com.gmweb.repo.RefreshTokenRepository refreshTokens;

  @BeforeEach void seed() {
    refreshTokens.deleteAll(); audits.deleteAll(); users.deleteAll();
    save("admin", "ADMIN"); save("operator", "OPERATOR");
  }

  private User save(String username, String role) {
    User user = new User(); user.setUsername(username); user.setRole(role);
    user.setPassword(encoder.encode("Secret123!")); user.setEnabled(true); return users.save(user);
  }

  private String token(String username) throws Exception {
    String body = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content("{\"username\":\"" + username + "\",\"password\":\"Secret123!\"}"))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data").path("token").asText();
  }

  @Test void onlyAdminCanManageAndListDoesNotExposePassword() throws Exception {
    String operator = token("operator");
    mvc.perform(get("/api/users").header("Authorization", "Bearer " + operator)).andExpect(status().isForbidden());
    String admin = token("admin");
    mvc.perform(get("/api/users").header("Authorization", "Bearer " + admin))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[0].password").doesNotExist());
  }

  @Test void adminCanCreateDisableRoleAndChangePassword() throws Exception {
    String admin = token("admin");
    String created = mvc.perform(post("/api/users").header("Authorization", "Bearer " + admin)
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"username\":\"new-user\",\"password\":\"Strong123!\",\"role\":\"viewer\"}"))
        .andExpect(status().isCreated()).andExpect(jsonPath("$.data.password").doesNotExist())
        .andExpect(jsonPath("$.data.incarnation").doesNotExist())
        .andExpect(jsonPath("$.data.businessIncarnation").doesNotExist())
        .andReturn().getResponse().getContentAsString();
    long id = json.readTree(created).path("data").path("id").asLong();
    mvc.perform(patch("/api/users/" + id + "/enabled").header("Authorization", "Bearer " + admin)
        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.enabled").value(false));
    mvc.perform(patch("/api/users/" + id + "/role").header("Authorization", "Bearer " + admin)
        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"operator\"}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.role").value("OPERATOR"));
    mvc.perform(patch("/api/users/" + id + "/password").header("Authorization", "Bearer " + admin)
        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"NewPass123!\"}"))
        .andExpect(status().isOk());
    assertThat(encoder.matches("NewPass123!", users.findById(id).orElseThrow().getPassword())).isTrue();
    assertThat(audits.count()).isEqualTo(4);
  }

  @Test void weakPasswordIsRejected() throws Exception {
    mvc.perform(post("/api/users").header("Authorization", "Bearer " + token("admin"))
        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"weak\",\"password\":\"password\"}"))
        .andExpect(status().isBadRequest());
  }
}
