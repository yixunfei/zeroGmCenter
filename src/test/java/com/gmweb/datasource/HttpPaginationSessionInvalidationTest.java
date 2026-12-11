package com.gmweb.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.HttpOffsetPagination;
import com.gmweb.datasource.DataContract.HttpPagination;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.http.MockOffsetApi;
import com.gmweb.datasource.http.MockPageApi;
import com.gmweb.model.Game;
import com.gmweb.model.RemoteConnection;
import com.gmweb.model.User;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.routing.RoutingContract.BindingForm;
import com.gmweb.routing.RoutingContract.DatasetForm;
import com.gmweb.routing.RoutingContract.Distribution;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.routing.RoutingContract.RouteForm;
import com.gmweb.routing.ScopePolicy;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * H03-UI-EVIDENCE-01: a real registration PUT on the API (version bump) invalidates an already
 * open HTTP pagination session — the per-page execution-policy guard re-plans live, the next
 * sequence is rejected with a clear re-run message and no further page request leaves the
 * platform — while a freshly opened session plans against the adjusted registration. All remote
 * traffic is the isolated local MockPageApi; no real endpoint is involved.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:httpPaginationSession;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.dynamic-api.allow-private=true"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class HttpPaginationSessionInvalidationTest {
  private static final HttpPagination PROTOCOL =
      new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 600000);

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired RemoteConnectionRepository remotes;
  private String admin;
  private long gameId;

  @DynamicPropertySource
  static void key(DynamicPropertyRegistry properties) {
    byte[] key = new byte[32];
    new java.security.SecureRandom().nextBytes(key);
    properties.add("app.data-platform.encryption-key", () -> Base64.getEncoder().encodeToString(key));
  }

  @BeforeEach void setup() throws Exception {
    String suffix = UUID.randomUUID().toString();
    admin = login("session-admin-" + suffix);
    Game game = new Game();
    game.setTenantId(1L);
    game.setGameKey(suffix);
    game.setName("Pagination session");
    gameId = games.save(game).getId();
  }

  @Test void registrationPutInvalidatesTheOpenSessionWithoutFurtherPageRequests() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "invalidate", "Invalidate players",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode created = call(post("/api/data-platform/bindings"), binding(datasetId, sourceId, PROTOCOL), admin, 200);
      long bindingId = created.path("id").asLong();
      long version = created.path("version").asLong();
      call(post("/api/data-platform/routes"), new RouteForm(datasetId, bindingId, "invalidate-route",
          new ScopePolicy(Map.of()), 0, true, 0), admin, 200);

      JsonNode session = call(post("/api/data-platform/read/" + datasetId + "/sessions"), preview(), admin, 200);
      String token = session.path("cursor").asText();
      assertThat(session.path("batch").path("rows").size()).isEqualTo(200);
      long pageRequestsAtOpen = api.paths().stream().filter(path -> path.contains("page=")).count();
      assertThat(pageRequestsAtOpen).isEqualTo(3); // pages 1-2 plus the lookahead of the full batch

      // a real registration adjustment bumps the version, so the captured stamp no longer matches
      HttpPagination adjusted = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size",
          50, 10000, 1000000, 100000000, 600000);
      call(put("/api/data-platform/bindings/" + bindingId), binding(datasetId, sourceId, adjusted, version), admin, 200);

      var denied = perform(post("/api/data-platform/sessions/" + token + "/next"), Map.of("sequence", 1), admin);
      assertThat(denied.getStatus()).isEqualTo(409);
      assertThat(body(denied)).contains("已变更"); // the guard's clear re-run message, not a silent error
      // the metadata fetch inside the PUT is expected; not one further PAGE request left
      assertThat(api.paths().stream().filter(path -> path.contains("page=")).count()).isEqualTo(pageRequestsAtOpen);

      // a fresh session re-plans against the adjusted registration (page_size=50 is now sent)
      JsonNode reopened = call(post("/api/data-platform/read/" + datasetId + "/sessions"), preview(), admin, 200);
      assertThat(reopened.path("batch").path("rows").size()).isEqualTo(200);
      assertThat(api.paths().stream().filter(path -> path.contains("page=")).skip(pageRequestsAtOpen).toList())
          .isNotEmpty()
          .allMatch(path -> path.contains("page_size=50"));
    }
  }

  /**
   * R34 (offset): an offset registration PUT bumps the binding version, so an already open offset
   * session is rejected on its next batch with the clear re-run message and zero further window
   * requests, while a freshly opened session plans against the adjusted window size.
   */
  @Test void offsetRegistrationPutInvalidatesTheOpenSessionWithoutFurtherWindowRequests() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      long sourceId = httpConnection(api.baseUrl());
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "offinvalidate", "Offset invalidate",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      HttpOffsetPagination protocol = new HttpOffsetPagination("data.items", "data.has_next", "data.offset",
          "offset", "limit", 100, 10000, 1000000, 100000000, 600000);
      JsonNode created = call(post("/api/data-platform/bindings"),
          offsetBinding(datasetId, sourceId, protocol, 0), admin, 200);
      long bindingId = created.path("id").asLong();
      long version = created.path("version").asLong();
      call(post("/api/data-platform/routes"), new RouteForm(datasetId, bindingId, "offinvalidate-route",
          new ScopePolicy(Map.of()), 0, true, 0), admin, 200);

      JsonNode session = call(post("/api/data-platform/read/" + datasetId + "/sessions"), preview(), admin, 200);
      String token = session.path("cursor").asText();
      assertThat(session.path("batch").path("rows").size()).isEqualTo(200);
      long windowRequestsAtOpen = api.paths().stream().filter(path -> path.contains("offset=")).count();
      assertThat(windowRequestsAtOpen).isEqualTo(3); // windows 0/100 plus the lookahead of the full batch

      HttpOffsetPagination adjusted = new HttpOffsetPagination("data.items", "data.has_next", "data.offset",
          "offset", "limit", 50, 10000, 1000000, 100000000, 600000);
      call(put("/api/data-platform/bindings/" + bindingId), offsetBinding(datasetId, sourceId, adjusted, version), admin, 200);

      var denied = perform(post("/api/data-platform/sessions/" + token + "/next"), Map.of("sequence", 1), admin);
      assertThat(denied.getStatus()).isEqualTo(409);
      assertThat(body(denied)).contains("已变更");
      assertThat(api.paths().stream().filter(path -> path.contains("offset=")).count()).isEqualTo(windowRequestsAtOpen);

      // a fresh session re-plans against the adjusted registration (limit=50 is now sent)
      JsonNode reopened = call(post("/api/data-platform/read/" + datasetId + "/sessions"), preview(), admin, 200);
      assertThat(reopened.path("batch").path("rows").size()).isEqualTo(200);
      assertThat(api.paths().stream().filter(path -> path.contains("offset=")).skip(windowRequestsAtOpen).toList())
          .isNotEmpty()
          .allMatch(path -> path.contains("limit=50"));
    }
  }

  /**
   * R34 twin (cursor): a cursor registration PUT bumps the binding version, so an already open
   * cursor session is rejected on its next batch with the clear re-run message and zero further
   * page requests, while a freshly opened session reads against the adjusted page size.
   */
  @Test void cursorRegistrationPutInvalidatesTheOpenSessionWithoutFurtherPageRequests() throws Exception {
    try (com.gmweb.datasource.http.MockCursorApi api = new com.gmweb.datasource.http.MockCursorApi(script -> {})) {
      long sourceId = httpConnection(api.baseUrl());
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "cursorinvalidate", "Cursor invalidate",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      DataContract.HttpCursorPagination protocol = new DataContract.HttpCursorPagination(
          "data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 1000000, 100000000, 600000);
      JsonNode created = call(post("/api/data-platform/bindings"),
          cursorBinding(datasetId, sourceId, protocol, 0), admin, 200);
      long bindingId = created.path("id").asLong();
      long version = created.path("version").asLong();
      call(post("/api/data-platform/routes"), new RouteForm(datasetId, bindingId, "cursorinvalidate-route",
          new ScopePolicy(Map.of()), 0, true, 0), admin, 200);

      JsonNode session = call(post("/api/data-platform/read/" + datasetId + "/sessions"), preview(), admin, 200);
      String token = session.path("cursor").asText();
      assertThat(session.path("batch").path("rows").size()).isEqualTo(200);
      // snapshot every path observed so far (metadata fetches and the session open included);
      // the 200-row batch needs pages 1-2 plus its lookahead page 3
      List<String> pathsAtOpen = api.paths();
      assertThat(pathsAtOpen.stream().filter(path -> path.contains("cursor=")).count())
          .as("two cursor pages consumed plus the lookahead")
          .isEqualTo(2);

      // adjust the registration in a pagination-only way (the page size stays 100; the budget
      // changes) so the version bump invalidates the open session's captured stamp
      DataContract.HttpCursorPagination adjusted = new DataContract.HttpCursorPagination(
          "data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 5000, 1000000, 100000000, 600000);
      call(put("/api/data-platform/bindings/" + bindingId), cursorBinding(datasetId, sourceId, adjusted, version), admin, 200);

      var denied = perform(post("/api/data-platform/sessions/" + token + "/next"), Map.of("sequence", 1), admin);
      assertThat(denied.getStatus()).isEqualTo(409);
      assertThat(body(denied)).contains("已变更");
      // zero further cursor pages after the version bump (the PUT's metadata fetch may re-read
      // the metadata path, but no request with a cursor parameter ever leaves)
      List<String> pathsAfterDeny = api.paths();
      assertThat(pathsAfterDeny.size()).isLessThanOrEqualTo(pathsAtOpen.size() + 1); // +1: the PUT metadata fetch
      assertThat(pathsAfterDeny.stream().filter(path -> path.contains("cursor=")).count())
          .as("no further cursor page after the version bump")
          .isEqualTo(pathsAtOpen.stream().filter(path -> path.contains("cursor=")).count());

      // a fresh session re-plans against the adjusted registration and reads the same batch
      JsonNode reopened = call(post("/api/data-platform/read/" + datasetId + "/sessions"), preview(), admin, 200);
      assertThat(reopened.path("batch").path("rows").size()).isEqualTo(200);
      assertThat(api.paths().stream().filter(path -> path.contains("cursor=")).count())
          .isGreaterThan(pathsAtOpen.stream().filter(path -> path.contains("cursor=")).count());
    }
  }

  private BindingForm cursorBinding(long datasetId, long sourceId, DataContract.HttpCursorPagination protocol, long version) {
    return new BindingForm(datasetId, sourceId, "Session players", "data.items", "/players",
        List.of(new FieldMapping("id", "id"), new FieldMapping("name", "name")), List.of(), List.of(),
        Distribution.DEDICATED_OBJECT, true, version, null, null, protocol);
  }

  /** An empty context resolves to the default deployment shape; the session reads 200 rows per batch. */
  private Map<Object, Object> preview() {
    return Map.of("context", Map.of(), "fields", List.of("id", "name"), "filters", List.of(), "sort", List.of(), "limit", 200);
  }

  private long httpConnection(MockPageApi api) throws Exception {
    return httpConnection(api.baseUrl());
  }

  private long httpConnection(String baseUrl) throws Exception {
    RemoteConnection remote = new RemoteConnection();
    remote.setName("session-api-" + UUID.randomUUID());
    remote.setBaseUrl(baseUrl);
    remote.setAuthType("NONE");
    long remoteId = remotes.save(remote).getId();
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, remoteId, 10);
    return call(post("/api/data-platform/connections"),
        new ConnectionForm("Session Page API-" + UUID.randomUUID(), "session invalidation", settings, "", true, 0), admin, 200).path("id").asLong();
  }

  private BindingForm offsetBinding(long datasetId, long sourceId, HttpOffsetPagination protocol, long version) {
    return new BindingForm(datasetId, sourceId, "Session players", "data.items", "/players",
        List.of(new FieldMapping("id", "id"), new FieldMapping("name", "name")), List.of(), List.of(),
        Distribution.DEDICATED_OBJECT, true, version, null, protocol);
  }

  private Field field(JsonNode metadata, String name) throws Exception {
    for (JsonNode item : metadata)
      if (item.path("name").asText().equals(name)) return json.treeToValue(item, Field.class);
    throw new AssertionError("missing metadata field: " + name);
  }

  private BindingForm binding(long datasetId, long sourceId, HttpPagination protocol, long version) {
    return new BindingForm(datasetId, sourceId, "Session players", "data.items", "/players",
        List.of(new FieldMapping("id", "id"), new FieldMapping("name", "name")), List.of(), List.of(),
        Distribution.DEDICATED_OBJECT, true, version, protocol);
  }

  private BindingForm binding(long datasetId, long sourceId, HttpPagination protocol) {
    return binding(datasetId, sourceId, protocol, 0);
  }

  private String login(String username) throws Exception {
    User user = new User();
    user.setUsername(username);
    user.setPassword(encoder.encode("page-test-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    users.save(user);
    return call(post("/api/auth/login"), Map.of("username", username, "password", "page-test-password"), null, 200).path("token").asText();
  }

  private org.springframework.mock.web.MockHttpServletResponse perform(MockHttpServletRequestBuilder request, Object body, String token) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    return mvc.perform(request).andReturn().getResponse();
  }

  private String body(org.springframework.mock.web.MockHttpServletResponse response) throws Exception {
    return new String(response.getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
  }

  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    var response = perform(request, body, token);
    assertThat(response.getStatus()).as("HTTP response status: %s", body(response)).isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
