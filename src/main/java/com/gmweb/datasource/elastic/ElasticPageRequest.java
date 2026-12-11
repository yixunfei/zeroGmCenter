package com.gmweb.datasource.elastic;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.json.JsonData;
import java.io.StringReader;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Owns the one in-flight search of a cursor on the shared Elasticsearch transport. */
final class ElasticPageRequest {
  private final ElasticsearchAsyncClient client;
  private CompletableFuture<SearchResponse<JsonData>> pending;
  private boolean closed;

  ElasticPageRequest(ElasticsearchClient client) {
    this.client = new ElasticsearchAsyncClient(client._transport(), client._transportOptions());
  }

  SearchResponse<JsonData> read(String payload) throws Exception {
    var request = start(payload);
    try {
      return request.get();
    } catch (InterruptedException interrupted) {
      request.cancel(false);
      Thread.currentThread().interrupt();
      throw interrupted;
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof Exception cause) throw cause;
      if (failure.getCause() instanceof Error cause) throw cause;
      throw failure;
    } finally {
      synchronized (this) {
        pending = null;
      }
    }
  }

  private synchronized CompletableFuture<SearchResponse<JsonData>> start(String payload) {
    if (closed) throw new CancellationException("搜索会话已关闭");
    pending = client.search(builder -> builder.withJson(new StringReader(payload)), JsonData.class);
    return pending;
  }

  void cancel() {
    CompletableFuture<SearchResponse<JsonData>> request;
    synchronized (this) {
      if (closed) return;
      closed = true;
      request = pending;
    }
    if (request != null) request.cancel(false);
  }
}
