package com.gmweb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Tenant;
import com.gmweb.model.User;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.JwtService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:security-regression;MODE=MySQL;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class SecurityRegressionMockMvcTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired TenantRepository tenants;
  @Autowired PasswordEncoder encoder;
  @Autowired JwtService jwt;
  private User admin;
  private User other;
  private String bearer;

  @BeforeEach void seed() {
    Tenant tenant = new Tenant();
    tenant.setTenantKey(UUID.randomUUID().toString());
    tenant.setName("Regression tenant");
    tenant = tenants.save(tenant);
    admin = user("ADMIN", tenant.getId());
    other = user("VIEWER", 1L);
    bearer = "Bearer " + jwt.issue(admin);
  }

  @Test void anonymousAndInvalidTokensReceiveUnauthorized() throws Exception {
    mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/users").header("Authorization", "Bearer invalid"))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/login")).andExpect(status().isOk());
    mvc.perform(get("/custom/players")).andExpect(status().isOk());
  }

  @Test void userListsAndCreationStayInTheCurrentTenant() throws Exception {
    mvc.perform(get("/api/users").header("Authorization", bearer))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1));
    mvc.perform(get("/api/users").param("username", other.getUsername()).header("Authorization", bearer))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
    String name = UUID.randomUUID().toString();
    mvc.perform(post("/api/users").header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(Map.of("username", name, "password", "Strong123!"))))
        .andExpect(status().isCreated());
    assertThat(users.findByUsername(name).orElseThrow().getTenantId()).isEqualTo(admin.getTenantId());
  }

  @Test void anotherTenantsUserCannotBeModified() throws Exception {
    for (var entry : Map.of("enabled", "{\"enabled\":false}", "role", "{\"role\":\"ADMIN\"}",
        "password", "{\"password\":\"Changed123!\"}").entrySet()) {
      mvc.perform(patch("/api/users/" + other.getId() + "/" + entry.getKey())
          .header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON).content(entry.getValue()))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(post("/api/users/" + other.getId() + "/reset-password").header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"Changed123!\"}"))
        .andExpect(status().isBadRequest());
    User unchanged = users.findById(other.getId()).orElseThrow();
    assertThat(unchanged.isEnabled()).isTrue();
    assertThat(unchanged.getRole()).isEqualTo("VIEWER");
    assertThat(encoder.matches("Strong123!", unchanged.getPassword())).isTrue();
  }

  @Test void failedLoginAttemptsArePersistedAndLockTheAccount() throws Exception {
    for (int attempt = 1; attempt <= 5; attempt++) {
      login(admin, "wrong").andExpect(status().isUnauthorized());
      assertThat(users.findById(admin.getId()).orElseThrow().getFailedLoginAttempts()).isEqualTo(attempt);
    }
    User locked = users.findById(admin.getId()).orElseThrow();
    assertThat(locked.getLockedUntil()).isNotNull();
    login(admin, "Strong123!").andExpect(status().isUnauthorized());
    assertThat(users.findById(admin.getId()).orElseThrow().getLockedUntil()).isEqualTo(locked.getLockedUntil());
  }

  @Test void refreshRotatesOnceAndPasswordResetRevokesIt() throws Exception {
    User target = user("VIEWER", admin.getTenantId());
    MvcResult loggedIn = login(target, "Strong123!").andExpect(status().isOk()).andReturn();
    Cookie initial = loggedIn.getResponse().getCookie("refresh_token");
    assertThat(initial).isNotNull();
    assertThat(initial.isHttpOnly()).isTrue();
    assertThat(initial.getSecure()).isFalse();
    MvcResult refreshed = mvc.perform(post("/api/auth/refresh").cookie(initial))
        .andExpect(status().isOk()).andReturn();
    Cookie rotated = refreshed.getResponse().getCookie("refresh_token");
    assertThat(rotated.getValue()).isNotEqualTo(initial.getValue());
    mvc.perform(post("/api/auth/refresh").cookie(initial)).andExpect(status().isUnauthorized());
    mvc.perform(post("/api/users/" + target.getId() + "/reset-password").header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"Changed123!\"}"))
        .andExpect(status().isOk());
    mvc.perform(post("/api/auth/refresh").cookie(rotated)).andExpect(status().isUnauthorized());
  }

  private org.springframework.test.web.servlet.ResultActions login(User user, String password) throws Exception {
    return mvc.perform(post("/api/auth/login").with(request -> {
      request.setRemoteAddr(user.getUsername());
      return request;
    }).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(Map.of("username", user.getUsername(), "password", password))));
  }

  private User user(String role, Long tenantId) {
    User user = new User();
    user.setUsername(UUID.randomUUID().toString());
    user.setTenantId(tenantId);
    user.setRole(role);
    user.setPassword(encoder.encode("Strong123!"));
    return users.save(user);
  }
}
