package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.HttpCursorPagination;
import com.gmweb.datasource.DataContract.HttpOffsetPagination;
import com.gmweb.datasource.DataContract.HttpPagination;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.model.RemoteConnection;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.service.SecretProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * Session-level pagination boundary against the isolated local test API: openCursor requires
 * exactly one registered pagination protocol — page/pageSize or offset/limit — on the physical
 * request and never silently drops filters or sorts. The binding namespace of a real planner
 * request (data.items) must not interfere with the protocol dot paths, and every window request
 * must carry the connection credentials.
 */
class HttpDataSessionPaginationTest {
  private static final HttpPagination PROTOCOL =
      new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 600000);
  private static final HttpOffsetPagination OFFSET_PROTOCOL =
      new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 100000000, 600000);

  @Test
  void openCursorWithoutTheRegisteredProtocolStaysPreviewOnly() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      HttpDataSession session = session(api);
      assertThatThrownBy(() -> session.openCursor(request(null, List.of()), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("未登记完整分页协议");
      assertThatThrownBy(() -> session.openCursor(
          request(PROTOCOL, List.of(new Filter("id", Operator.EQ, 1))), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("服务端筛选");
      assertThat(api.paths()).isEmpty(); // rejected before any request leaves
    }
  }

  @Test
  void openCursorWithTheProtocolDrainsAllPagesAndSendsBearerAuthOnEveryRequest() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.requiredAuthorization = "Bearer fixture-token")) {
      HttpDataSession session = session(api);
      List<Map<String, Object>> rows;
      try (QueryCursor cursor = session.openCursor(request(PROTOCOL, List.of()), null)) {
        assertThat(cursor.consistency()).contains("HTTP");
        rows = drain(cursor);
      }
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      assertThat(api.paths()).hasSize(5);
      assertThat(api.authorizations()).hasSize(5).containsOnly("Bearer fixture-token");
    }
  }

  /** Mirrors what the dataset planner sends: a preview namespace plus the registered protocol. */
  private ReadRequest request(HttpPagination protocol, List<Filter> filters) {
    return new ReadRequest("data.items", "/players", List.of("id", "name"), filters, List.of(), 20, null, protocol);
  }

  /** Mirrors what the dataset planner sends for an offset-registered binding. */
  private ReadRequest offsetRequest(HttpOffsetPagination protocol, List<Filter> filters) {
    return new ReadRequest("data.items", "/players", List.of("id", "name"), filters, List.of(), 20, null, null, protocol);
  }

  /** The offset twin of the page drain: every window carries the connection credentials. */
  @Test
  void openCursorWithTheOffsetProtocolDrainsAllWindowsAndSendsBearerAuthOnEveryRequest() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.requiredAuthorization = "Bearer fixture-token")) {
      HttpDataSession session = session(api.baseUrl());
      List<Map<String, Object>> rows;
      try (QueryCursor cursor = session.openCursor(offsetRequest(OFFSET_PROTOCOL, List.of()), null)) {
        assertThat(cursor.consistency()).contains("HTTP");
        rows = drain(cursor);
      }
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      assertThat(api.paths()).hasSize(5);
      assertThat(api.paths().get(0)).contains("offset=0&");
      assertThat(api.authorizations()).hasSize(5).containsOnly("Bearer fixture-token");
    }
  }

  /**
   * Defensive double check of the registration layer (R36): a physical request carrying both
   * protocols is rejected fail-closed before any request leaves, whatever produced it.
   */
  @Test
  void openCursorWithBothProtocolsFailsClosedBeforeAnyRequest() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      HttpDataSession session = session(api.baseUrl());
      ReadRequest both = new ReadRequest("data.items", "/players", List.of("id", "name"), List.of(), List.of(),
          20, null, PROTOCOL, OFFSET_PROTOCOL);
      assertThatThrownBy(() -> session.openCursor(both, null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("同时登记了多种分页协议");
      assertThatThrownBy(() -> session.openCursor(offsetRequest(OFFSET_PROTOCOL,
          List.of(new Filter("id", Operator.EQ, 1))), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("服务端筛选");
      assertThat(api.paths()).isEmpty(); // rejected before any request leaves
    }
  }

  // -------------------------------------------------- cursor protocol (H03-HTTP-CURSOR R1)

  private static final HttpCursorPagination CURSOR_PROTOCOL =
      new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 1000000, 100000000, 600000);

  /** Mirrors what the dataset planner sends for a cursor-registered binding. */
  private ReadRequest cursorRequest(HttpCursorPagination protocol, List<Filter> filters) {
    return new ReadRequest("data.items", "/players", List.of("id", "name"), filters, List.of(), 20, null,
        null, null, protocol);
  }

  /** The cursor twin of the page drain: every page carries the connection credentials. */
  @Test
  void openCursorWithTheCursorProtocolDrainsAllPagesAndSendsBearerAuthOnEveryRequest() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.requiredAuthorization = "Bearer fixture-token")) {
      HttpDataSession session = session(api.baseUrl());
      List<Map<String, Object>> rows;
      try (QueryCursor cursor = session.openCursor(cursorRequest(CURSOR_PROTOCOL, List.of()), null)) {
        assertThat(cursor.consistency()).contains("HTTP");
        rows = drain(cursor);
      }
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      assertThat(api.paths()).hasSize(5);
      assertThat(api.paths().get(0)).isEqualTo("/players");
      assertThat(api.paths().get(1)).isEqualTo("/players?cursor=cur-1");
      assertThat(api.authorizations()).hasSize(5).containsOnly("Bearer fixture-token");
    }
  }

  /** R36 twin: page + cursor and offset + cursor on one physical request fail closed. */
  @Test
  void openCursorWithTheCursorProtocolPlusAnotherProtocolFailsClosed() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpDataSession session = session(api.baseUrl());
      ReadRequest pageAndCursor = new ReadRequest("data.items", "/players", List.of("id", "name"), List.of(), List.of(),
          20, null, PROTOCOL, null, CURSOR_PROTOCOL);
      assertThatThrownBy(() -> session.openCursor(pageAndCursor, null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("同时登记了多种分页协议");
      ReadRequest offsetAndCursor = new ReadRequest("data.items", "/players", List.of("id", "name"), List.of(), List.of(),
          20, null, null, OFFSET_PROTOCOL, CURSOR_PROTOCOL);
      assertThatThrownBy(() -> session.openCursor(offsetAndCursor, null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("同时登记了多种分页协议");
      assertThat(api.paths()).isEmpty(); // rejected before any request leaves
    }
  }

  /** Filters are never silently dropped on the cursor path either. */
  @Test
  void openCursorWithTheCursorProtocolRejectsServerSideFilters() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpDataSession session = session(api.baseUrl());
      assertThatThrownBy(() -> session.openCursor(
          cursorRequest(CURSOR_PROTOCOL, List.of(new Filter("id", Operator.EQ, 1))), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("服务端筛选");
      assertThat(api.paths()).isEmpty();
    }
  }

  private HttpDataSession session(MockPageApi api) {
    return session(api.baseUrl());
  }

  private HttpDataSession session(String baseUrl) {
    RemoteConnection remote = new RemoteConnection();
    remote.setName("session-pagination-" + System.nanoTime());
    remote.setBaseUrl(baseUrl);
    remote.setAuthType("BEARER");
    remote.setSecretReferenceId(3L);
    remote.setEnabled(true);
    RemoteConnectionRepository remotes = mock(RemoteConnectionRepository.class);
    when(remotes.findByTenantIdAndId(7L, 42L)).thenReturn(Optional.of(remote));
    RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
    SecretProvider secrets = mock(SecretProvider.class);
    when(secrets.resolve(7L, 3L)).thenReturn("fixture-token");
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, 42L, 5);
    return new HttpDataSession(settings, 7L, remotes, http, secrets);
  }

  private List<Map<String, Object>> drain(QueryCursor cursor) throws Exception {
    List<Map<String, Object>> rows = new ArrayList<>();
    Map<String, Object> row;
    while ((row = cursor.next()) != null) rows.add(row);
    return rows;
  }
}
