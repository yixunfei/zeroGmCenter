package com.gmweb.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.AdminMfaFactor;
import com.gmweb.model.User;
import com.gmweb.platform.EnvSecretResolver;
import com.gmweb.repo.AdminMfaFactorRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.JwtService;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {"app.worker.scheduling.enabled=false", "app.auth.cookie-secure=false"})
@AutoConfigureMockMvc
class OidcSignInTest {
  private static final String ID = "gmweb-fixture";
  private static final String SECRET = "synthetic-oidc-fixture-secret";
  private static final String CALLBACK_PATH = "/api/auth/oidc/callback/gmweb";
  private static final String CALLBACK = "http://127.0.0.1:18888" + CALLBACK_PATH;
  private static final Provider PROVIDER = new Provider();
  private static final String TEST_PASSWORD = "Fixture!OIDC20";

  @Autowired MockMvc mvc;
  @Autowired UserRepository users;
  @Autowired AdminMfaFactorRepository factors;
  @Autowired PasswordEncoder passwords;
  @Autowired ObjectMapper mapper;
  @Autowired JwtService jwt;
  @SpyBean EnvSecretResolver seeds;

  @DynamicPropertySource
  static void options(DynamicPropertyRegistry properties) throws Exception {
    properties.add("app.auth.oidc.enabled", () -> true);
    properties.add("app.auth.oidc.allow-loopback", () -> true);
    properties.add("app.auth.oidc.issuer", () -> PROVIDER.issuer);
    properties.add("app.auth.oidc.client-id", () -> ID);
    properties.add("app.auth.oidc.client-secret", () -> SECRET);
    properties.add("app.auth.oidc.redirect-uri", () -> CALLBACK);
    String path = System.getenv("GM_PLATFORM_MYSQL");
    if (path == null || path.isBlank()) return;
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(path)));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    properties.add("spring.datasource.url", () -> descriptor.path("url").asText());
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @AfterAll
  static void stopProvider() throws Exception { PROVIDER.server.close(); }

  @Test
  void verifiedExternalIdentityReceivesLocalRoleAndLinkRevocationInvalidatesBothTokens() throws Exception {
    var admin = fixtureUser("ADMIN");
    var viewer = fixtureUser("VIEWER");
    String subject = "viewer-" + UUID.randomUUID();
    long link = link(jwt.issue(admin), viewer.getId(), subject);
    MvcResult callback = authorizeAndReturn(subject, "correct");
    assertThat(callback.getResponse().getHeader("Location")).isEqualTo("/login?oidc=complete");
    Cookie refresh = callback.getResponse().getCookie("refresh_token");
    assertThat(refresh).isNotNull();
    assertThat(refresh.isHttpOnly()).isTrue();
    assertThat(callback.getResponse().getContentAsString()).isEmpty();
    var refreshed = mvc.perform(post("/api/auth/refresh").cookie(refresh))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.role").value("VIEWER")).andReturn();
    String access = access(refreshed);
    assertThat(jwt.claims(access).get("oidcId", Number.class).longValue()).isEqualTo(link);
    mvc.perform(get("/api/auth/me").header("Authorization", bearer(access)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.username").value(viewer.getUsername()))
        .andExpect(jsonPath("$.data.tenantId").value(1));
    mvc.perform(post("/api/security/oidc/links/" + link + "/revoke").header("Authorization", bearer(jwt.issue(admin))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.enabled").value(false));
    assertThat(link(jwt.issue(admin), viewer.getId(), subject)).isEqualTo(link);
    mvc.perform(get("/api/auth/me").header("Authorization", bearer(access))).andExpect(status().isUnauthorized());
    mvc.perform(post("/api/auth/refresh").cookie(refreshed.getResponse().getCookie("refresh_token")))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void invalidStateIssuerAudienceNonceAndUnlinkedIdentityCannotMintLocalSessions() throws Exception {
    var admin = fixtureUser("ADMIN");
    var viewer = fixtureUser("VIEWER");
    String subject = "bad-token-" + UUID.randomUUID();
    link(jwt.issue(admin), viewer.getId(), subject);
    int received = PROVIDER.tokenRequests.get();
    assertFailed(authorizeAndReturn(subject, "state"));
    assertThat(PROVIDER.tokenRequests.get()).isEqualTo(received);
    for (String fault : List.of("issuer", "audience", "nonce")) assertFailed(authorizeAndReturn(subject, fault));
    assertFailed(authorizeAndReturn("unlinked-" + UUID.randomUUID(), "correct"));
  }

  @Test
  void oidcMfaRequiresItsOwnCsrfProtectedChallenge() throws Exception {
    var admin = fixtureUser("ADMIN");
    var viewer = fixtureUser("VIEWER");
    String subject = "mfa-" + UUID.randomUUID();
    long link = link(jwt.issue(admin), viewer.getId(), subject);
    var factor = new AdminMfaFactor();
    factor.setTenantId(1L);
    factor.setUserId(viewer.getId());
    factor.setSecretReference("GMWEB_MFA_OIDC_FIXTURE");
    factor.setConfirmed(true);
    factors.saveAndFlush(factor);
    doReturn("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ").when(seeds).resolve(anyString());
    var callback = authorizeAndReturn(subject, "correct");
    assertThat(callback.getResponse().getHeader("Location")).isEqualTo("/login?oidc=mfa");
    assertThat(callback.getResponse().getCookie("refresh_token")).isNull();
    var session = (MockHttpSession) callback.getRequest().getSession(false);
    var challenge = mvc.perform(get("/api/auth/oidc/challenge").session(session))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
    var csrf = mapper.readTree(challenge.getResponse().getContentAsString()).path("data");
    String body = mapper.writeValueAsString(Map.of("code", totp()));
    mvc.perform(post("/api/auth/oidc/finish").session(session).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isForbidden());
    var success = mvc.perform(post("/api/auth/oidc/finish").session(session).contentType(MediaType.APPLICATION_JSON).content(body)
        .header(csrf.path("header").asText(), csrf.path("token").asText())).andExpect(status().isOk()).andReturn();
    var claims = jwt.claims(access(success));
    assertThat(claims.get("mfaAt")).isInstanceOf(Number.class);
    assertThat(claims.get("oidcId", Number.class).longValue()).isEqualTo(link);
    mvc.perform(get("/api/auth/oidc/challenge")).andExpect(status().isUnauthorized());
  }

  private MvcResult authorizeAndReturn(String subject, String fault) throws Exception {
    var started = mvc.perform(request(get("/api/auth/oidc/authorize/gmweb"))).andExpect(status().is3xxRedirection()).andReturn();
    var query = fields(URI.create(started.getResponse().getHeader("Location")).getRawQuery());
    assertThat(query).containsEntry("code_challenge_method", "S256").containsEntry("redirect_uri", CALLBACK)
        .containsKeys("state", "nonce", "code_challenge");
    String code = UUID.randomUUID().toString();
    PROVIDER.grants.put(code, new Grant(subject, query.get("nonce"), query.get("code_challenge"), fault));
    return mvc.perform(request(get(CALLBACK_PATH)).session((MockHttpSession) started.getRequest().getSession(false))
        .param("state", "state".equals(fault) ? "unmatched-state" : query.get("state")).param("code", code))
        .andExpect(status().is3xxRedirection()).andReturn();
  }

  private static MockHttpServletRequestBuilder request(MockHttpServletRequestBuilder request) {
    return request.with(value -> { value.setScheme("http"); value.setServerName("127.0.0.1"); value.setServerPort(18888); return value; });
  }

  private static void assertFailed(MvcResult result) {
    assertThat(result.getResponse().getHeader("Location")).isEqualTo("/login?oidc=failed");
    assertThat(result.getResponse().getCookie("refresh_token")).isNull();
  }

  private long link(String admin, long user, String subject) throws Exception {
    var result = mvc.perform(post("/api/security/oidc/links").header("Authorization", bearer(admin))
        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("userId", user, "subject", subject))))
        .andExpect(status().isOk()).andReturn();
    return mapper.readTree(result.getResponse().getContentAsString()).path("data").path("id").asLong();
  }

  private User fixtureUser(String role) {
    var user = new User();
    user.setUsername("oidc-" + UUID.randomUUID());
    user.setPassword(passwords.encode(TEST_PASSWORD));
    user.setTenantId(1L);
    user.setRole(role);
    return users.saveAndFlush(user);
  }

  private String access(MvcResult result) throws Exception {
    return mapper.readTree(result.getResponse().getContentAsString()).path("data").path("token").asText();
  }

  private static String bearer(String value) { return "Bearer " + value; }

  private static String totp() throws Exception {
    Mac mac = Mac.getInstance("HmacSHA1");
    mac.init(new SecretKeySpec("12345678901234567890".getBytes(StandardCharsets.US_ASCII), "HmacSHA1"));
    byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(Instant.now().getEpochSecond() / 30).array());
    int value = ByteBuffer.wrap(hash, hash[hash.length - 1] & 15, 4).getInt() & Integer.MAX_VALUE;
    return String.format(Locale.ROOT, "%06d", value % 1_000_000);
  }

  private static Map<String, String> fields(String input) {
    Map<String, String> result = new LinkedHashMap<>();
    for (String item : input.split("&")) {
      String[] pair = item.split("=", 2);
      result.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
    }
    return result;
  }

  private record Grant(String subject, String nonce, String challenge, String fault) {}

  private static final class Provider extends Dispatcher {
    private final MockWebServer server = new MockWebServer();
    private final ObjectMapper mapper = new ObjectMapper();
    private final RSAKey signing;
    private final String issuer;
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    private final AtomicInteger tokenRequests = new AtomicInteger();

    private Provider() {
      try {
        signing = new RSAKeyGenerator(2048).keyID("fixture-key").generate();
        server.setDispatcher(this);
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0);
        issuer = "http://127.0.0.1:" + server.getPort();
      } catch (Exception error) {
        throw new IllegalStateException("Mock identity provider did not start", error);
      }
    }

    @Override
    public MockResponse dispatch(RecordedRequest request) {
      try {
        return switch (request.getRequestUrl().encodedPath()) {
          case "/.well-known/openid-configuration" -> response(200, Map.of(
              "issuer", issuer, "authorization_endpoint", issuer + "/authorize", "token_endpoint", issuer + "/token",
              "jwks_uri", issuer + "/jwks", "response_types_supported", List.of("code"),
              "subject_types_supported", List.of("public"), "id_token_signing_alg_values_supported", List.of("RS256"),
              "token_endpoint_auth_methods_supported", List.of("client_secret_basic"), "scopes_supported", List.of("openid")));
          case "/jwks" -> response(200, Map.of("keys", List.of(signing.toPublicJWK().toJSONObject())));
          case "/token" -> issue(request);
          default -> response(404, Map.of("error", "not_found"));
        };
      } catch (Exception invalid) {
        return new MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody("{\"error\":\"invalid_grant\"}");
      }
    }

    private MockResponse issue(RecordedRequest request) throws Exception {
      tokenRequests.incrementAndGet();
      var form = fields(request.getBody().readUtf8());
      var grant = grants.remove(form.get("code"));
      String expected = "Basic " + Base64.getEncoder().encodeToString((ID + ":" + SECRET).getBytes(StandardCharsets.UTF_8));
      if (grant == null || !CALLBACK.equals(form.get("redirect_uri")) || !expected.equals(request.getHeader("Authorization")))
        return response(400, Map.of("error", "invalid_grant"));
      String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
          .digest(form.get("code_verifier").getBytes(StandardCharsets.US_ASCII)));
      if (!challenge.equals(grant.challenge())) return response(400, Map.of("error", "invalid_grant"));
      Instant now = Instant.now();
      var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signing.getKeyID()).build(),
          new JWTClaimsSet.Builder().issuer("issuer".equals(grant.fault()) ? issuer + "/other" : issuer)
              .subject(grant.subject()).audience("audience".equals(grant.fault()) ? "other-client" : ID)
              .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(180)))
              .claim("nonce", "nonce".equals(grant.fault()) ? "other-nonce" : grant.nonce())
              .claim("groups", List.of("ADMIN")).build());
      token.sign(new RSASSASigner(signing));
      return response(200, Map.of("access_token", "fixture-access", "token_type", "Bearer", "expires_in", 180,
          "id_token", token.serialize()));
    }

    private MockResponse response(int code, Object body) throws Exception {
      return new MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(mapper.writeValueAsString(body));
    }
  }
}
