package com.gmweb.datasource.elastic;

import com.gmweb.datasource.ConnectionFailure;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataConnector.Session;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.model.DataSource;
import com.gmweb.queryexecution.ExecutionPermits;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.service.AuditService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElasticsearchPreviewPreparationTest {
  @Test void concreteIndexFetchesOneCurrentMappingPerAttempt() throws Exception {
    try (var fixture = new Fixture("players", "players"); var execution = context()) {
      assertThat(fixture.preview().rows()).singleElement().satisfies(row -> {
        assertThat(row).containsOnlyKeys("id");
        assertThat(((Number) row.get("id")).longValue()).isEqualTo(7L);
      });
      assertThat(fixture.mappings.get()).isEqualTo(1);
      assertThat(fixture.searches.get()).isEqualTo(1);
      verify(fixture.connections, times(2)).lease(1);

      fixture.mapping.set(mapping("players", "name"));
      assertThatThrownBy(fixture::preview).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("id");
      assertThat(fixture.mappings.get()).isEqualTo(2);
      assertThat(fixture.searches.get()).isEqualTo(1);
    }
  }

  @Test void aliasRevalidatesAfterTheExecutionLeaseAndRejectsChangedMapping() throws Exception {
    try (var fixture = new Fixture("current-players", "players-0001"); var execution = context()) {
      fixture.replacement.set(mapping("players-0002", "name"));
      assertThatThrownBy(fixture::preview).isInstanceOf(ConnectionFailure.class);
      assertThat(fixture.mappings.get()).isEqualTo(2);
      assertThat(fixture.searches.get()).isZero();
      verify(fixture.connections, times(2)).lease(1);
    }
  }

  private static BackgroundExecutionContext context() {
    return new BackgroundExecutionContext(1L, 1L, null, "reader");
  }

  private static String mapping(String index, String field) {
    return "{\"%s\":{\"mappings\":{\"properties\":{\"%s\":{\"type\":\"long\"}}}}}".formatted(index, field);
  }

  private static final class Fixture implements AutoCloseable {
    private final AtomicInteger mappings = new AtomicInteger();
    private final AtomicInteger searches = new AtomicInteger();
    private final AtomicReference<String> mapping;
    private final AtomicReference<String> replacement = new AtomicReference<>();
    private final HttpServer server;
    private final DataConnectionService connections = mock(DataConnectionService.class);
    private final Session session;
    private final DataAccessService access;
    private final ReadRequest request;

    private Fixture(String object, String backing) throws Exception {
      mapping = new AtomicReference<>(mapping(backing, "id"));
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/" + object + "/_mapping", exchange -> {
        mappings.incrementAndGet();
        String response = mapping.get();
        String next = replacement.getAndSet(null);
        if (next != null) mapping.set(next);
        reply(exchange, response);
      });
      server.createContext("/" + object + "/_search", exchange -> {
        searches.incrementAndGet();
        reply(exchange, """
            {"took":1,"timed_out":false,"_shards":{"total":1,"successful":1,"failed":0},
             "hits":{"hits":[{"_index":"players","_id":"7","_source":{"id":7}}]}}
            """);
      });
      server.start();
      var connector = new ElasticsearchConnector();
      var settings = new ConnectionSettings(ConnectorType.ELASTICSEARCH, "127.0.0.1", server.getAddress().getPort(),
          object, "reader", null, false, false, null, 5);
      session = connector.open(settings, "fixture-password", 1);
      var source = new DataSource();
      when(connections.require(1)).thenReturn(source);
      when(connections.settings(source)).thenReturn(settings);
      var lease = mock(ConnectorSessions.Lease.class);
      when(lease.session()).thenReturn(session);
      when(connections.lease(1)).thenReturn(lease);
      access = new DataAccessService(connections, null, null, mock(AuditService.class),
          new ConnectorCatalog(List.of(connector)), new ExecutionPermits());
      request = new ReadRequest("", object, List.of("id"), List.of(), List.of(), 20);
    }

    private ReadResult preview() {
      return access.read(1, request, "reader");
    }

    private static void reply(HttpExchange exchange, String json) throws IOException {
      try {
        exchange.getRequestBody().readAllBytes();
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("X-Elastic-Product", "Elasticsearch");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      } finally {
        exchange.close();
      }
    }

    @Override public void close() throws Exception {
      try { session.close(); }
      finally { server.stop(0); }
    }
  }
}
