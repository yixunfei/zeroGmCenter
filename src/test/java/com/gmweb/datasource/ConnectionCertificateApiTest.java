package com.gmweb.datasource;

import com.fasterxml.jackson.databind.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import javax.net.ssl.*;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Certificate expiry boundaries: direct TLS reading, honest unsupported/na states, real expiry math. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:connectionCertificates;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.dynamic-api.allow-private=true"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ConnectionCertificateApiTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired PasswordEncoder encoder;
  private String admin;
  private String operator;

  @DynamicPropertySource
  static void key(DynamicPropertyRegistry properties) {
    byte[] key = new byte[32];
    new java.security.SecureRandom().nextBytes(key);
    properties.add("app.data-platform.encryption-key", () -> Base64.getEncoder().encodeToString(key));
  }

  @BeforeEach void setup() throws Exception {
    String suffix = UUID.randomUUID().toString();
    admin = login("cert-admin-" + suffix);
    operator = login("cert-operator-" + suffix, "OPERATOR");
  }

  @Test void readsCertificateExpiryThroughADirectTlsHandshake() throws Exception {
    HttpsServer tls = tlsServer("valid.p12");
    try {
      long id = connection(tls.getAddress().getPort(), true);
      JsonNode info = call(get("/api/data-platform/connections/" + id + "/certificate"), null, admin, 200);
      assertThat(info.path("supported").asBoolean()).isTrue();
      assertThat(info.path("status").asText()).isEqualTo("VALID");
      assertThat(info.path("subject").asText()).contains("gmweb-test-valid");
      assertThat(info.path("daysRemaining").asLong()).isGreaterThan(30000);
      assertThat(info.path("notAfter").asText()).isNotBlank();
    } finally { tls.stop(0); }
  }

  @Test void expiredCertificatesAreReportedAsExpiredWithNonPositiveDays() throws Exception {
    HttpsServer tls = tlsServer("expired.p12");
    try {
      long id = connection(tls.getAddress().getPort(), true);
      JsonNode info = call(get("/api/data-platform/connections/" + id + "/certificate"), null, admin, 200);
      assertThat(info.path("status").asText()).isEqualTo("EXPIRED");
      assertThat(info.path("daysRemaining").asLong()).isLessThanOrEqualTo(0);
      assertThat(info.path("subject").asText()).contains("gmweb-test-expired");
    } finally { tls.stop(0); }
  }

  @Test void plainHttpEndpointsFailTheTlsHandshakeHonestly() throws Exception {
    HttpServer plain = plainServer();
    try {
      long id = connection(plain.getAddress().getPort(), true);
      JsonNode info = call(get("/api/data-platform/connections/" + id + "/certificate"), null, admin, 200);
      assertThat(info.path("status").asText()).isEqualTo("ERROR");
      assertThat(info.path("message").asText()).contains("TLS 握手");
    } finally { plain.stop(0); }
  }

  @Test void connectionsWithoutTlsAreNotApplicable() throws Exception {
    long id = connection(9, false);
    JsonNode info = call(get("/api/data-platform/connections/" + id + "/certificate"), null, admin, 200);
    assertThat(info.path("status").asText()).isEqualTo("NOT_APPLICABLE");
    assertThat(info.path("message").asText()).contains("未启用 TLS");
  }

  @Test void protocolUpgradeTypesAreExplicitlyUnsupported() throws Exception {
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.MYSQL, "localhost", 3306, "game",
        "reader", "", true, false, null, 5);
    ConnectionForm form = new ConnectionForm("CertUpgrade", "Certificate test", settings, "cert-test-password", true, 0);
    long id = call(post("/api/data-platform/connections"), form, admin, 200).path("id").asLong();
    JsonNode info = call(get("/api/data-platform/connections/" + id + "/certificate"), null, admin, 200);
    assertThat(info.path("status").asText()).isEqualTo("UNSUPPORTED");
    assertThat(info.path("message").asText()).contains("升级 TLS");
  }

  @Test void certificateInspectionRequiresAdministratorRole() throws Exception {
    long id = connection(9, false);
    call(get("/api/data-platform/connections/" + id + "/certificate"), null, operator, 403);
    call(get("/api/data-platform/connections/" + id + "/certificate"), null, admin, 200);
  }

  private long connection(int port, boolean tls) throws Exception {
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.ELASTICSEARCH, "127.0.0.1", port, "game",
        "reader", "", tls, false, null, 5);
    ConnectionForm form = new ConnectionForm("CertCheck-" + UUID.randomUUID(), "Certificate test", settings, "cert-test-password", true, 0);
    return call(post("/api/data-platform/connections"), form, admin, 200).path("id").asLong();
  }

  /** Real TLS server backed by a pre-generated self-signed keystore from src/test/resources/certs. */
  private HttpsServer tlsServer(String keystore) throws Exception {
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (var input = getClass().getResourceAsStream("/certs/" + keystore)) {
      store.load(input, "changeit".toCharArray());
    }
    KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    managers.init(store, "changeit".toCharArray());
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(managers.getKeyManagers(), null, null);
    HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(context));
    server.createContext("/", exchange -> {
      try {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
      } finally { exchange.close(); }
    });
    server.start();
    return server;
  }

  private HttpServer plainServer() throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
      } finally { exchange.close(); }
    });
    server.start();
    return server;
  }

  private String login(String name) throws Exception { return login(name, "ADMIN"); }

  private String login(String name, String role) throws Exception {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("cert-test-password"));
    user.setRole(role);
    user.setTenantId(1L);
    users.save(user);
    return call(post("/api/auth/login"), Map.of("username", name, "password", "cert-test-password"), null, 200)
        .path("token").asText();
  }

  private org.springframework.mock.web.MockHttpServletResponse perform(MockHttpServletRequestBuilder request, Object body, String token) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    return mvc.perform(request).andReturn().getResponse();
  }

  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    var response = perform(request, body, token);
    assertThat(response.getStatus()).as("HTTP response status: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    return json.readTree(response.getContentAsByteArray()).path("data");
  }
}
