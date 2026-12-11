package com.gmweb.remote;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import com.gmweb.model.RemoteConnection;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.service.ConnectorEndpointResolver;
import com.gmweb.service.RemoteCommandExecutor;
import com.gmweb.service.RemoteOutcomeUnknownException;
import com.gmweb.service.SecretProvider;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.test.StepVerifier;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RemoteHttpClientTest {
  @Test void controlledRequestsPreserveTheValidatedEncoding() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      var client = new RemoteHttpClient(WebClient.builder(), 0, 1, 1500, "", true);
      String path = "测试角色 + 1";
      String query = "隔离 奖励 + 100% &";
      String url = server.url("/assets/").newBuilder().addPathSegment(path).addQueryParameter("q", query).build().toString();
      server.enqueue(new MockResponse().setBody("{\"ok\":true}"));
      server.enqueue(new MockResponse().setBody("{\"ok\":true}"));

      assertThat(client.requestControlled("GET", url, Map.of(), null, Map.class).block()).containsEntry("ok", true);
      assertThat(client.getControlled(url, Map.of(), Duration.ofSeconds(2)).block().status()).isEqualTo(200);
      for (int index = 0; index < 2; index++) {
        var received = server.takeRequest(1, TimeUnit.SECONDS).getRequestUrl();
        assertThat(received.pathSegments()).containsExactly("assets", path);
        assertThat(received.queryParameter("q")).isEqualTo(query);
      }
    }
  }

  @Test void remoteCommandSendsOneStableKeyAndRequiresCompleteResult() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      var client = new RemoteHttpClient(WebClient.builder(), 2, 1, 1500, "", true);
      var connections = mock(RemoteConnectionRepository.class);
      var connection = new RemoteConnection();
      connection.setName("mock");
      connection.setBaseUrl(server.url("/").toString());
      connection.setEnabled(true);
      when(connections.findByTenantIdAndName(1L, "mock")).thenReturn(Optional.of(connection));
      var endpoints = new ConnectorEndpointResolver(connections, mock(SecretProvider.class), client);
      var executor = new RemoteCommandExecutor(endpoints);
      var definition = new CommandDefinition();
      definition.setCommandKey("rewards.grant");
      definition.setExecutorRef("connection:mock#/grant");
      var task = new OperationTask();
      task.setId(123L);
      task.setTenantId(1L);
      task.setTotalItems(2);
      task.setIdempotencyKey("rewards-key");
      task.setCommandDestinationStamp(endpoints.commandStamp(1L, definition.getExecutorRef()));

      server.enqueue(new MockResponse().setResponseCode(503).setBody("response lost"));
      assertThatThrownBy(() -> executor.execute(definition, Map.of(), task)).isInstanceOf(RemoteOutcomeUnknownException.class);
      assertThat(server.getRequestCount()).isEqualTo(1);
      assertThat(server.takeRequest(1, TimeUnit.SECONDS).getHeader("X-Idempotency-Key")).isEqualTo("rewards-key");
      server.enqueue(new MockResponse().setResponseCode(204));
      assertThatThrownBy(() -> executor.execute(definition, Map.of(), task)).isInstanceOf(RemoteOutcomeUnknownException.class);
      server.enqueue(new MockResponse().setBody("{\"succeeded\":1,\"failed\":0}"));
      assertThatThrownBy(() -> executor.execute(definition, Map.of(), task)).isInstanceOf(RemoteOutcomeUnknownException.class);
      server.enqueue(new MockResponse().setBody("{\"succeeded\":1,\"failed\":1}"));
      var result = executor.execute(definition, Map.of(), task);
      assertThat(result.succeeded()).isEqualTo(1);
      assertThat(result.failed()).isEqualTo(1);
      assertThat(server.getRequestCount()).isEqualTo(4);
      for (int attempt = 0; attempt < 3; attempt++)
        assertThat(server.takeRequest(1, TimeUnit.SECONDS).getHeader("X-Idempotency-Key")).isEqualTo("rewards-key");
      connection.setVersion(1);
      assertThatThrownBy(() -> executor.execute(definition, Map.of(), task)).isInstanceOf(IllegalArgumentException.class);
      assertThat(server.getRequestCount()).isEqualTo(4);
    }
  }
  @Test void directMethodsRejectPrivateTargetsByDefault() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      var client = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", false);
      String url = server.url("/").toString();
      assertThatThrownBy(() -> client.get(url, String.class)).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> client.post(url, Map.of(), Map.class)).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> client.requestControlled("GET", url, Map.of(), null, Map.class)).isInstanceOf(IllegalArgumentException.class);
      assertThat(server.getRequestCount()).isZero();
    }
  }

  @Test void deliveryDoesNotFollowRedirectsOrReplayAfterAnInterruptedResponse() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      var client = new RemoteHttpClient(WebClient.builder(), 2, 1, 1500, "", true);
      String url = server.url("/mail").toString();
      var headers = Map.of("X-Idempotency-Key", "mail-original");
      server.enqueue(new MockResponse().setResponseCode(307).setHeader("Location", server.url("/other")));
      assertThatThrownBy(() -> client.requestForDelivery("POST", url, headers, Map.of("title", "test"), Map.class).block())
          .isInstanceOf(RemoteHttpClient.RemoteHttpException.class);
      assertThat(server.takeRequest(1, TimeUnit.SECONDS).getPath()).isEqualTo("/mail");
      assertThat(server.takeRequest(100, TimeUnit.MILLISECONDS)).isNull();

      server.enqueue(new MockResponse().setBody("{\"accepted\":true}").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
      assertThatThrownBy(() -> client.requestForDelivery("POST", url, headers, Map.of("title", "test"), Map.class).block())
          .isInstanceOf(RuntimeException.class);
      assertThat(server.takeRequest(1, TimeUnit.SECONDS).getHeader("X-Idempotency-Key")).isEqualTo("mail-original");
      assertThat(server.takeRequest(100, TimeUnit.MILLISECONDS)).isNull();
    }
  }

  @Test void signsRequestsAndMapsErrors() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      server.enqueue(new MockResponse().setResponseCode(500).setBody("bad"));
      server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"ok\":true}").addHeader("Content-Type", "application/json"));
      var client = new RemoteHttpClient(WebClient.builder(), 1, 1, 5000, "secret", true);
      StepVerifier.create(client.post(server.url("/").toString(), Map.of("x", 1), Map.class))
          .expectNextMatches(x -> Boolean.TRUE.equals(x.get("ok"))).verifyComplete();
      assertThat(server.getRequestCount()).isEqualTo(2);
      assertThat(server.takeRequest().getHeader("X-Signature")).isNotNull();
    }
  }

  @Test void allowsMockWebServerOnlyWithExplicitPrivateOptIn() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"ok\":true}").addHeader("Content-Type", "application/json"));
      var client = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
      StepVerifier.create(client.get(server.url("/").toString(), Map.class))
          .expectNextMatches(x -> Boolean.TRUE.equals(x.get("ok"))).verifyComplete();
    }
  }

  @Test void doesNotFollowRedirectToPrivateTarget() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      server.enqueue(new MockResponse().setResponseCode(302).addHeader("Location", "http://127.0.0.1:1/internal"));
      var client = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
      StepVerifier.create(client.get(server.url("/").toString(), String.class)).expectComplete().verify();
      assertThat(server.getRequestCount()).isEqualTo(1);
    }
  }

  @Test void responseBodyIsNotIncludedInRemoteErrorMessage() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      server.enqueue(new MockResponse().setResponseCode(500).setBody("SECRET_RESPONSE_BODY"));
      var client = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
      StepVerifier.create(client.get(server.url("/").toString(), String.class))
          .expectErrorSatisfies(error -> assertThat(error.getMessage()).doesNotContain("SECRET_RESPONSE_BODY")).verify();
    }
  }
}
