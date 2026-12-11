package com.gmweb.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.HttpCursorPagination;
import com.gmweb.datasource.DataContract.HttpOffsetPagination;
import com.gmweb.datasource.DataContract.HttpPagination;
import com.gmweb.datasource.DataContract.ValueType;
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
 * Registration API boundary for the HTTP pagination protocol: only HTTP_JSON connections may
 * register it, the saved contract is echoed back verbatim, and bindings without it keep working.
 * Metadata comes from the isolated local MockPageApi; no real endpoint is involved.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:httpPagination;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.dynamic-api.allow-private=true"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class HttpPaginationRegistrationTest {
  private static final HttpPagination PROTOCOL =
      new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 600000);
  private static final HttpOffsetPagination OFFSET_PROTOCOL =
      new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 100000000, 600000);

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired RemoteConnectionRepository remotes;
  @Autowired com.gmweb.repo.TenantRepository tenants;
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
    admin = login("page-admin-" + suffix, "ADMIN");
    Game game = new Game();
    game.setTenantId(1L);
    game.setGameKey(suffix);
    game.setName("Pagination");
    gameId = games.save(game).getId();
  }

  @Test void httpBindingAcceptsAndEchoesTheRegisteredPaginationProtocol() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      Field id = field(metadata, "id");
      Field name = field(metadata, "name");
      assertThat(id.type()).isEqualTo(ValueType.INTEGER);
      long datasetId = call(post("/api/data-platform/datasets"),
          new DatasetForm(gameId, "paged", "Paged players", List.of(id, name), 0), admin, 200).path("id").asLong();
      JsonNode view = call(post("/api/data-platform/bindings"), binding(datasetId, sourceId, "Paged players", PROTOCOL), admin, 200);
      assertThat(view.path("httpPagination").path("itemsField").asText()).isEqualTo("data.items");
      assertThat(view.path("httpPagination").path("hasNextField").asText()).isEqualTo("data.has_next");
      assertThat(view.path("httpPagination").path("pageEchoField").asText()).isEqualTo("data.page");
      assertThat(view.path("httpPagination").path("pageParam").asText()).isEqualTo("page");
      assertThat(view.path("httpPagination").path("pageSize").asInt()).isEqualTo(100);
      JsonNode plain = call(post("/api/data-platform/bindings"), binding(datasetId, sourceId, "Preview players", null), admin, 200);
      assertThat(plain.hasNonNull("httpPagination")).isFalse(); // registrations stay optional
    }
  }

  @Test void nonHttpConnectionsRejectThePaginationProtocolRegistration() throws Exception {
    ConnectionSettings mysql = new ConnectionSettings(ConnectorType.MYSQL, "localhost", 3306, "game", "reader", "", true, false, null, 10);
    long sourceId = call(post("/api/data-platform/connections"),
        new ConnectionForm("MySQL guard", "pagination rejection", mysql, "guard-password", true, 0), admin, 200).path("id").asLong();
    long datasetId = call(post("/api/data-platform/datasets"),
        new DatasetForm(gameId, "guard", "Guard players", List.of(new Field("id", ValueType.INTEGER, true)), 0), admin, 200).path("id").asLong();
    var response = perform(post("/api/data-platform/bindings"), binding(datasetId, sourceId, "Guard binding", PROTOCOL), admin);
    assertThat(response.getStatus()).isEqualTo(400);
    assertThat(body(response)).contains("HTTP_JSON");
  }

  /**
   * A binding referenced by routes may still register, adjust or remove its pagination
   * registration: nothing but httpPagination changes, the version bumps so old execution stamps
   * expire, and the re-read catalog echoes the removal (fail closed for later reads).
   */
  @Test void paginationOnlyEditsOfARoutedBindingAllowRegisteringAdjustingAndRemoving() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "edit", "Edit players",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode created = call(post("/api/data-platform/bindings"), binding(datasetId, sourceId, "Edit players", PROTOCOL), admin, 200);
      long bindingId = created.path("id").asLong();
      long version = created.path("version").asLong();
      call(post("/api/data-platform/routes"), new RouteForm(datasetId, bindingId, "edit-route",
          new ScopePolicy(Map.of()), 0, true, 0), admin, 200);
      HttpPagination adjusted = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size",
          50, 10000, 1000000, 100000000, 600000);
      JsonNode updated = call(put("/api/data-platform/bindings/" + bindingId),
          binding(datasetId, sourceId, "Edit players", adjusted, version), admin, 200);
      assertThat(updated.path("httpPagination").path("pageSize").asInt()).isEqualTo(50);
      assertThat(updated.path("version").asLong()).isEqualTo(version + 1);
      JsonNode removed = call(put("/api/data-platform/bindings/" + bindingId),
          binding(datasetId, sourceId, "Edit players", null, version + 1), admin, 200);
      assertThat(removed.hasNonNull("httpPagination")).isFalse();
      JsonNode reread = call(get("/api/data-platform/datasets/" + datasetId + "/bindings"), null, admin, 200);
      assertThat(reread.get(0).path("httpPagination").isNull()).isTrue();
    }
  }

  /** Any other change to a routed binding still follows the copy-as-new-binding rule. */
  @Test void otherFieldChangesOfARoutedBindingStillRequireANewBinding() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "guard2", "Guard two",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode created = call(post("/api/data-platform/bindings"), binding(datasetId, sourceId, "Guard two", PROTOCOL), admin, 200);
      long bindingId = created.path("id").asLong();
      call(post("/api/data-platform/routes"), new RouteForm(datasetId, bindingId, "guard-route",
          new ScopePolicy(Map.of()), 0, true, 0), admin, 200);
      var form = binding(datasetId, sourceId, "Renamed binding", PROTOCOL);
      var response = perform(put("/api/data-platform/bindings/" + bindingId), form, admin);
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(body(response)).contains("路由引用");
    }
  }

  /** Version conflicts surface as a clear 409, never as a silent overwrite. */
  @Test void staleVersionBindingEditsAreRejectedAsConflicts() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "conflict", "Conflict players",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode created = call(post("/api/data-platform/bindings"), binding(datasetId, sourceId, "Conflict players", PROTOCOL, 0), admin, 200);
      long bindingId = created.path("id").asLong();
      // a real change bumps the stored version to 1, so the original form (version 0) is now stale
      call(put("/api/data-platform/bindings/" + bindingId), binding(datasetId, sourceId, "Conflict players", adjusted(), 0), admin, 200);
      var response = perform(put("/api/data-platform/bindings/" + bindingId), binding(datasetId, sourceId, "Conflict players", PROTOCOL, 0), admin);
      assertThat(response.getStatus()).isEqualTo(409);
      assertThat(body(response)).contains("绑定已变更");
    }
  }

  /**
   * H03-UI-EVIDENCE-01: the registration gate is enforced on the API itself, not only by hiding
   * the UI for read-only users; a rejected direct call leaves the stored registration untouched.
   */
  @Test void nonAdminDirectCallsCannotRegisterOrModifyAndLeaveTheConfigUnchanged() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "readonly", "Readonly players",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode created = call(post("/api/data-platform/bindings"), binding(datasetId, sourceId, "Readonly players", PROTOCOL), admin, 200);
      long bindingId = created.path("id").asLong();
      long version = created.path("version").asLong();
      String reader = login("page-reader-" + gameId, "USER");
      var deniedPost = perform(post("/api/data-platform/bindings"), binding(datasetId, sourceId, "Reader binding", PROTOCOL), reader);
      assertThat(deniedPost.getStatus()).isEqualTo(403);
      var deniedPut = perform(put("/api/data-platform/bindings/" + bindingId), binding(datasetId, sourceId, "Readonly players", adjusted(), version), reader);
      assertThat(deniedPut.getStatus()).isEqualTo(403);
      JsonNode reread = call(get("/api/data-platform/datasets/" + datasetId + "/bindings"), null, admin, 200);
      assertThat(reread).hasSize(1); // the denied POST created nothing
      assertThat(reread.get(0).path("version").asLong()).isEqualTo(version); // the denied PUT changed nothing
      assertThat(reread.get(0).path("httpPagination").path("pageSize").asInt()).isEqualTo(100);
    }
  }

  /** An administrator of another tenant cannot read or modify this tenant's registration either. */
  @Test void crossTenantAdminDirectCallsAreRejectedAndLeaveTheConfigUnchanged() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "tenant", "Tenant players",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode created = call(post("/api/data-platform/bindings"), binding(datasetId, sourceId, "Tenant players", PROTOCOL), admin, 200);
      long bindingId = created.path("id").asLong();
      long version = created.path("version").asLong();
      String foreignAdmin = login("page-foreign-" + gameId, "ADMIN", foreignTenantId());
      var denied = perform(put("/api/data-platform/bindings/" + bindingId), binding(datasetId, sourceId, "Tenant players", adjusted(), version), foreignAdmin);
      assertThat(denied.getStatus()).isEqualTo(400); // the dataset does not exist in the caller's tenant
      assertThat(body(denied)).contains("数据集不存在");
      JsonNode reread = call(get("/api/data-platform/datasets/" + datasetId + "/bindings"), null, admin, 200);
      assertThat(reread.get(0).path("version").asLong()).isEqualTo(version);
      assertThat(reread.get(0).path("httpPagination").path("pageSize").asInt()).isEqualTo(100);
    }
  }

  // ---------------------------------------------------- offset registration (C1–C9 / R35)

  /**
   * C1 (mutual exclusion): a binding registering both protocols is rejected before any connection
   * metadata read, with zero remote requests.
   */
  @Test void registeringBothPaginationProtocolsIsRejectedBeforeAnyRemoteRead() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "both", "Both players",
          List.of(new Field("id", ValueType.INTEGER, true), new Field("name", ValueType.STRING, true)), 0), admin, 200).path("id").asLong();
      var form = new BindingForm(datasetId, sourceId, "Both players", "data.items", "/players",
          List.of(new FieldMapping("id", "id"), new FieldMapping("name", "name")), List.of(), List.of(),
          Distribution.DEDICATED_OBJECT, true, 0, PROTOCOL, OFFSET_PROTOCOL);
      var response = perform(post("/api/data-platform/bindings"), form, admin);
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(body(response)).contains("只能登记一种分页协议");
      assertThat(api.paths()).isEmpty(); // rejected before any remote involvement
    }
  }

  // ---------------------------------------------------- cursor registration (H03-HTTP-CURSOR R1)

  private static final HttpCursorPagination CURSOR_PROTOCOL =
      new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 1000000, 100000000, 600000);

  /** C1 (cursor): page + cursor is rejected before any remote read, exactly like page + offset. */
  @Test void registeringPageAndCursorProtocolsTogetherIsRejectedBeforeAnyRemoteRead() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "pagecursor", "Page cursor",
          List.of(new Field("id", ValueType.INTEGER, true), new Field("name", ValueType.STRING, true)), 0), admin, 200).path("id").asLong();
      var form = new BindingForm(datasetId, sourceId, "Page cursor", "data.items", "/players",
          List.of(new FieldMapping("id", "id"), new FieldMapping("name", "name")), List.of(), List.of(),
          Distribution.DEDICATED_OBJECT, true, 0, PROTOCOL, null, CURSOR_PROTOCOL);
      var response = perform(post("/api/data-platform/bindings"), form, admin);
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(body(response)).contains("只能登记一种分页协议");
      assertThat(api.paths()).isEmpty();
    }
  }

  /** C1 (cursor): offset + cursor is rejected the same way. */
  @Test void registeringOffsetAndCursorProtocolsTogetherIsRejectedBeforeAnyRemoteRead() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "offcursor", "Offset cursor",
          List.of(new Field("id", ValueType.INTEGER, true), new Field("name", ValueType.STRING, true)), 0), admin, 200).path("id").asLong();
      var form = new BindingForm(datasetId, sourceId, "Offset cursor", "data.items", "/players",
          List.of(new FieldMapping("id", "id"), new FieldMapping("name", "name")), List.of(), List.of(),
          Distribution.DEDICATED_OBJECT, true, 0, null, OFFSET_PROTOCOL, CURSOR_PROTOCOL);
      var response = perform(post("/api/data-platform/bindings"), form, admin);
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(body(response)).contains("只能登记一种分页协议");
      assertThat(api.paths()).isEmpty();
    }
  }

  /** C7 (cursor): a cursor registration on an HTTP_JSON connection is saved and echoed verbatim. */
  @Test void httpBindingAcceptsAndEchoesTheRegisteredCursorProtocol() throws Exception {
    try (com.gmweb.datasource.http.MockCursorApi api = new com.gmweb.datasource.http.MockCursorApi(script -> {})) {
      long sourceId = httpConnection(api.baseUrl());
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "cursor", "Cursor players",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode view = call(post("/api/data-platform/bindings"), cursorBinding(datasetId, sourceId, "Cursor players", CURSOR_PROTOCOL), admin, 200);
      assertThat(view.path("httpCursorPagination").path("itemsField").asText()).isEqualTo("data.items");
      assertThat(view.path("httpCursorPagination").path("hasNextField").asText()).isEqualTo("data.has_next");
      assertThat(view.path("httpCursorPagination").path("nextCursorField").asText()).isEqualTo("data.next_cursor");
      assertThat(view.path("httpCursorPagination").path("cursorParam").asText()).isEqualTo("cursor");
      assertThat(view.path("httpCursorPagination").path("pageSize").asInt()).isEqualTo(100);
      assertThat(view.hasNonNull("httpPagination")).isFalse();
      assertThat(view.hasNonNull("httpOffsetPagination")).isFalse();
      JsonNode reread = call(get("/api/data-platform/datasets/" + datasetId + "/bindings"), null, admin, 200);
      assertThat(reread.get(0).path("httpCursorPagination").path("cursorParam").asText()).isEqualTo("cursor");
    }
  }

  /** C2 (cursor): the cursor protocol is rejected for non-HTTP connections exactly like the others. */
  @Test void nonHttpConnectionsRejectTheCursorProtocolRegistration() throws Exception {
    ConnectionSettings mysql = new ConnectionSettings(ConnectorType.MYSQL, "localhost", 3306, "game", "reader", "", true, false, null, 10);
    long sourceId = call(post("/api/data-platform/connections"),
        new ConnectionForm("MySQL cursor guard", "cursor rejection", mysql, "guard-password", true, 0), admin, 200).path("id").asLong();
    long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "cursorguard", "Cursor guard",
        List.of(new Field("id", ValueType.INTEGER, true)), 0), admin, 200).path("id").asLong();
    var response = perform(post("/api/data-platform/bindings"),
        cursorBinding(datasetId, sourceId, "Cursor guard", CURSOR_PROTOCOL), admin);
    assertThat(response.getStatus()).isEqualTo(400);
    assertThat(body(response)).contains("HTTP_JSON");
  }

  /**
   * C8 (cursor): cursor ↔ page ↔ removal are pagination-only changes on a routed binding; every
   * switch bumps the version so old execution stamps expire, and the re-read echoes the switch.
   */
  @Test void cursorSwitchesOfARoutedBindingArePaginationOnlyChanges() throws Exception {
    try (com.gmweb.datasource.http.MockCursorApi api = new com.gmweb.datasource.http.MockCursorApi(script -> {})) {
      long sourceId = httpConnection(api.baseUrl());
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "cursorswitch", "Cursor switch",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode created = call(post("/api/data-platform/bindings"),
          cursorBinding(datasetId, sourceId, "Cursor switch", CURSOR_PROTOCOL), admin, 200);
      long bindingId = created.path("id").asLong();
      long version = created.path("version").asLong();
      call(post("/api/data-platform/routes"), new RouteForm(datasetId, bindingId, "cursor-switch-route",
          new ScopePolicy(Map.of()), 0, true, 0), admin, 200);
      // cursor → page switch stays a pagination-only change on the referenced binding
      JsonNode switched = call(put("/api/data-platform/bindings/" + bindingId),
          binding(datasetId, sourceId, "Cursor switch", PROTOCOL, version), admin, 200);
      assertThat(switched.path("httpPagination").path("pageSize").asInt()).isEqualTo(100);
      assertThat(switched.path("httpCursorPagination").isNull()).isTrue();
      assertThat(switched.path("version").asLong()).isEqualTo(version + 1);
      // page → cursor back, then explicit removal of every protocol
      JsonNode back = call(put("/api/data-platform/bindings/" + bindingId),
          cursorBinding(datasetId, sourceId, "Cursor switch", CURSOR_PROTOCOL, version + 1), admin, 200);
      assertThat(back.path("httpCursorPagination").path("cursorParam").asText()).isEqualTo("cursor");
      JsonNode removed = call(put("/api/data-platform/bindings/" + bindingId),
          cursorBinding(datasetId, sourceId, "Cursor switch", null, version + 2), admin, 200);
      assertThat(removed.hasNonNull("httpCursorPagination")).isFalse();
      assertThat(removed.hasNonNull("httpPagination")).isFalse();
    }
  }

  /** C7: an offset registration on an HTTP_JSON connection is saved and echoed back verbatim. */
  @Test void httpBindingAcceptsAndEchoesTheRegisteredOffsetProtocol() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "offs", "Offset players",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode view = call(post("/api/data-platform/bindings"),
          offsetBinding(datasetId, sourceId, "Offset players", OFFSET_PROTOCOL), admin, 200);
      assertThat(view.path("httpOffsetPagination").path("itemsField").asText()).isEqualTo("data.items");
      assertThat(view.path("httpOffsetPagination").path("hasNextField").asText()).isEqualTo("data.has_next");
      assertThat(view.path("httpOffsetPagination").path("offsetEchoField").asText()).isEqualTo("data.offset");
      assertThat(view.path("httpOffsetPagination").path("offsetParam").asText()).isEqualTo("offset");
      assertThat(view.path("httpOffsetPagination").path("limitParam").asText()).isEqualTo("limit");
      assertThat(view.path("httpOffsetPagination").path("limit").asInt()).isEqualTo(100);
      assertThat(view.hasNonNull("httpPagination")).isFalse(); // the page slot stays empty
      JsonNode reread = call(get("/api/data-platform/datasets/" + datasetId + "/bindings"), null, admin, 200);
      assertThat(reread.get(0).path("httpOffsetPagination").path("limit").asInt()).isEqualTo(100);
    }
  }

  /** C2: the offset protocol is rejected for non-HTTP connections exactly like the page protocol. */
  @Test void nonHttpConnectionsRejectTheOffsetProtocolRegistration() throws Exception {
    ConnectionSettings mysql = new ConnectionSettings(ConnectorType.MYSQL, "localhost", 3306, "game", "reader", "", true, false, null, 10);
    long sourceId = call(post("/api/data-platform/connections"),
        new ConnectionForm("MySQL offset guard", "offset rejection", mysql, "guard-password", true, 0), admin, 200).path("id").asLong();
    long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "offguard", "Offset guard",
        List.of(new Field("id", ValueType.INTEGER, true)), 0), admin, 200).path("id").asLong();
    var response = perform(post("/api/data-platform/bindings"),
        offsetBinding(datasetId, sourceId, "Offset guard", OFFSET_PROTOCOL), admin);
    assertThat(response.getStatus()).isEqualTo(400);
    assertThat(body(response)).contains("HTTP_JSON");
  }

  /**
   * C8: page ↔ offset ↔ removal are pagination-only changes on a routed binding; the version
   * bumps so old execution stamps expire, and an explicit removal stays legal (the UA3 boundary:
   * omitting the field with the current version IS the explicit removal semantics).
   */
  @Test void offsetSwitchesOfARoutedBindingArePaginationOnlyChanges() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      long sourceId = httpConnection(api);
      JsonNode metadata = call(get("/api/data-platform/connections/" + sourceId + "/fields")
          .param("namespace", "data.items").param("object", "/players"), null, admin, 200);
      long datasetId = call(post("/api/data-platform/datasets"), new DatasetForm(gameId, "switch", "Switch players",
          List.of(field(metadata, "id"), field(metadata, "name")), 0), admin, 200).path("id").asLong();
      JsonNode created = call(post("/api/data-platform/bindings"),
          offsetBinding(datasetId, sourceId, "Switch players", OFFSET_PROTOCOL), admin, 200);
      long bindingId = created.path("id").asLong();
      long version = created.path("version").asLong();
      call(post("/api/data-platform/routes"), new RouteForm(datasetId, bindingId, "switch-route",
          new ScopePolicy(Map.of()), 0, true, 0), admin, 200);
      HttpOffsetPagination adjusted = new HttpOffsetPagination("data.items", "data.has_next", "data.offset",
          "offset", "limit", 50, 10000, 1000000, 100000000, 600000);
      JsonNode updated = call(put("/api/data-platform/bindings/" + bindingId),
          offsetBinding(datasetId, sourceId, "Switch players", adjusted, version), admin, 200);
      assertThat(updated.path("httpOffsetPagination").path("limit").asInt()).isEqualTo(50);
      assertThat(updated.path("version").asLong()).isEqualTo(version + 1);
      // offset → page switch on the same routed binding is equally a pagination-only change
      JsonNode switched = call(put("/api/data-platform/bindings/" + bindingId),
          binding(datasetId, sourceId, "Switch players", PROTOCOL, version + 1), admin, 200);
      assertThat(switched.path("httpPagination").path("pageSize").asInt()).isEqualTo(100);
      assertThat(switched.path("httpOffsetPagination").isNull()).isTrue();
      assertThat(switched.path("version").asLong()).isEqualTo(version + 2);
      // explicit removal of both protocols stays legal and fail-closes later reads
      JsonNode removed = call(put("/api/data-platform/bindings/" + bindingId),
          binding(datasetId, sourceId, "Switch players", null, version + 2), admin, 200);
      assertThat(removed.hasNonNull("httpPagination")).isFalse();
      assertThat(removed.hasNonNull("httpOffsetPagination")).isFalse();
    }
  }

  private long foreignTenantId() {
    com.gmweb.model.Tenant tenant = new com.gmweb.model.Tenant();
    tenant.setTenantKey("foreign-" + gameId);
    tenant.setName("Foreign tenant");
    return tenants.save(tenant).getId();
  }

  private long httpConnection(MockPageApi api) throws Exception {
    return httpConnection(api.baseUrl());
  }

  private long httpConnection(String baseUrl) throws Exception {
    RemoteConnection remote = new RemoteConnection();
    remote.setName("page-api-" + UUID.randomUUID());
    remote.setBaseUrl(baseUrl);
    remote.setAuthType("NONE");
    long remoteId = remotes.save(remote).getId();
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, remoteId, 10);
    return call(post("/api/data-platform/connections"),
        new ConnectionForm("Page API-" + UUID.randomUUID(), "pagination registration", settings, "", true, 0), admin, 200).path("id").asLong();
  }

  private Field field(JsonNode metadata, String name) throws Exception {
    for (JsonNode item : metadata)
      if (item.path("name").asText().equals(name)) return json.treeToValue(item, Field.class);
    throw new AssertionError("missing metadata field: " + name);
  }

  private BindingForm binding(long datasetId, long sourceId, String name, HttpPagination protocol) {
    return binding(datasetId, sourceId, name, protocol, 0);
  }

  private BindingForm binding(long datasetId, long sourceId, String name, HttpPagination protocol, long version) {
    return new BindingForm(datasetId, sourceId, name, "data.items", "/players",
        List.of(new FieldMapping("id", "id"), new FieldMapping("name", "name")), List.of(), List.of(),
        Distribution.DEDICATED_OBJECT, true, version, protocol);
  }

  private BindingForm offsetBinding(long datasetId, long sourceId, String name, HttpOffsetPagination protocol) {
    return offsetBinding(datasetId, sourceId, name, protocol, 0);
  }

  private BindingForm offsetBinding(long datasetId, long sourceId, String name, HttpOffsetPagination protocol, long version) {
    return new BindingForm(datasetId, sourceId, name, "data.items", "/players",
        List.of(new FieldMapping("id", "id"), new FieldMapping("name", "name")), List.of(), List.of(),
        Distribution.DEDICATED_OBJECT, true, version, null, protocol);
  }

  private BindingForm cursorBinding(long datasetId, long sourceId, String name, HttpCursorPagination protocol) {
    return cursorBinding(datasetId, sourceId, name, protocol, 0);
  }

  private BindingForm cursorBinding(long datasetId, long sourceId, String name, HttpCursorPagination protocol, long version) {
    return new BindingForm(datasetId, sourceId, name, "data.items", "/players",
        List.of(new FieldMapping("id", "id"), new FieldMapping("name", "name")), List.of(), List.of(),
        Distribution.DEDICATED_OBJECT, true, version, null, null, protocol);
  }

  /** Same contract with a different page size, so an update is a real, version-bumping change. */
  private HttpPagination adjusted() {
    return new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size",
        50, 10000, 1000000, 100000000, 600000);
  }

  private String login(String username, String role) throws Exception {
    return login(username, role, 1L);
  }

  private String login(String username, String role, long tenantId) throws Exception {
    User user = new User();
    user.setUsername(username);
    user.setPassword(encoder.encode("page-test-password"));
    user.setRole(role);
    user.setTenantId(tenantId);
    users.save(user);
    return call(post("/api/auth/login"), Map.of("username", username, "password", "page-test-password"), null, 200).path("token").asText();
  }

  private org.springframework.mock.web.MockHttpServletResponse perform(MockHttpServletRequestBuilder request, Object body, String token) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    return mvc.perform(request).andReturn().getResponse();
  }

  /** Mock responses default to ISO-8859-1; JSON bodies are UTF-8 so decode the raw bytes. */
  private String body(org.springframework.mock.web.MockHttpServletResponse response) throws Exception {
    return new String(response.getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
  }

  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    var response = perform(request, body, token);
    assertThat(response.getStatus()).as("HTTP response status: %s", body(response)).isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
