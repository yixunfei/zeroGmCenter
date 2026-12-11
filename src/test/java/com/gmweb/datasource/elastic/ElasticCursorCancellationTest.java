package com.gmweb.datasource.elastic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.ClosePointInTimeRequest;
import co.elastic.clients.elasticsearch.core.ClosePointInTimeResponse;
import co.elastic.clients.elasticsearch.core.OpenPointInTimeRequest;
import co.elastic.clients.elasticsearch.core.OpenPointInTimeResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QueryCursor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ElasticCursorCancellationTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closesThePitAndCancelsAnInFlightSearch(boolean grouped) throws Exception {
    var transport = mock(ElasticsearchTransport.class);
    when(transport.jsonpMapper()).thenReturn(new JacksonJsonpMapper());
    doReturn(OpenPointInTimeResponse.of(response -> response.id("fixture-pit")))
        .when(transport).performRequest(any(OpenPointInTimeRequest.class), any(), any());
    doReturn(ClosePointInTimeResponse.of(response -> response.succeeded(true).numFreed(1)))
        .when(transport).performRequest(any(ClosePointInTimeRequest.class), any(), any());
    var response = new CompletableFuture<SearchResponse<JsonData>>();
    var dispatched = new CountDownLatch(1);
    doAnswer(call -> {
      dispatched.countDown();
      return response;
    }).when(transport).performRequestAsync(any(), any(), any());

    var client = new ElasticsearchClient(transport);
    var columns = List.of(new Field("id", ValueType.INTEGER, false));
    var aggregation = grouped
        ? new Aggregation(List.of("id"), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)))
        : null;
    var request = new ReadRequest("", "players", List.of("id"), List.of(), List.of(), 200, aggregation);
    QueryCursor cursor = grouped
        ? new ElasticAggregateCursor(client, request, columns, Map.of(), 30)
        : new ElasticQueryCursor(client, request, columns, Map.of(), 30);
    var threads = Executors.newFixedThreadPool(2);
    try {
      var reading = threads.submit(cursor::next);
      assertThat(dispatched.await(5, TimeUnit.SECONDS)).isTrue();
      var closing = threads.submit(() -> {
        cursor.close();
        return null;
      });
      closing.get(2, TimeUnit.SECONDS);

      assertThat(response).isCancelled();
      assertThatThrownBy(() -> reading.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(CancellationException.class);
      cursor.close();
      assertThat(cursor.next()).isNull();
      verify(transport, times(1)).performRequest(any(ClosePointInTimeRequest.class), any(), any());
      verify(transport, times(1)).performRequestAsync(any(), any(), any());
      verify(transport, never()).close();
    } finally {
      response.cancel(false);
      threads.shutdownNow();
      cursor.close();
    }
  }
}
