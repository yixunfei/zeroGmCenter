package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.DataContract.HttpPagination;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.remote.RemoteUrlPolicy;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * H03-GATE-REPAIR / H03-CANCEL-01 acceptance: a {@code close()} that completes while a page
 * request is still in its pre-subscription preparation (URL policy validation, which performs DNS
 * in production) must prevent that request from ever creating a GET exchange subscription.
 *
 * <p>Real cursor, real {@link RemoteHttpClient} and WebClient; only the URL
 * validation is latch-controlled and the exchange is a local Mono — no external HTTP, no
 * credentials. The subscription counter observes the real exchange function, so a subscription is
 * never equated with entering {@code requestOnce} or with the request budget.
 *
 * <p>Timing per parameter: page 1 is fully read → the page-2 first send (200) or the retry after
 * its 429/503 backoff passes the terminal-state check → pauses inside URL validation before any
 * subscription exists → another thread's {@code close()} completes and returns → validation is
 * released → the old implementation subscribed here and only then discovered the terminal state.
 */
class HttpPaginationSubscriptionRaceTest {
  private static final HttpPagination PROTOCOL = new HttpPagination(
      "data.items", "data.has_next", "data.page", "page", "page_size",
      100, 10000, 1000000, 100000000, 600000);

  @ParameterizedTest(name = "close before subscription after status {0}")
  @ValueSource(ints = {200, 429, 503})
  void completedCloseMustPreventSubscriptionStillInUrlPreparation(int status) throws Exception {
    int beforeClose = status == 200 ? 1 : 2; // page-1 exchange plus the failing page-2 attempt
    CountDownLatch preparing = new CountDownLatch(1);
    CountDownLatch finishPreparation = new CountDownLatch(1);
    AtomicInteger preparations = new AtomicInteger();
    AtomicInteger subscriptions = new AtomicInteger();
    RemoteUrlPolicy policy = mock(RemoteUrlPolicy.class);
    when(policy.validate(anyString())).thenAnswer(call -> {
      // Pause the (beforeClose+1)-th preparation: the first attempt of page 2 for a 200 first
      // send, the page-2 retry after the backoff for 429/503. No subscription exists yet here.
      if (preparations.incrementAndGet() == beforeClose + 1) {
        preparing.countDown();
        if (!finishPreparation.await(5, TimeUnit.SECONDS))
          throw new IllegalStateException("test preparation gate timed out");
      }
      return URI.create(call.getArgument(0, String.class));
    });
    WebClient.Builder builder = WebClient.builder().exchangeFunction(request -> Mono.defer(() -> {
      int number = subscriptions.incrementAndGet();
      if (number == 2 && status != 200)
        return Mono.just(ClientResponse.create(HttpStatusCode.valueOf(status))
            .header("Retry-After", "0").body("").build());
      int page = number == 1 ? 1 : 2;
      String body = "{\"data\":{\"items\":[{\"id\":" + page
          + "}],\"has_next\":" + (page == 1) + ",\"page\":" + page + "}}";
      return Mono.just(ClientResponse.create(HttpStatus.OK).body(body).build());
    }));
    RemoteHttpClient http = new RemoteHttpClient(builder, 0, 1, 30000, "", policy);
    HttpPaginationCursor cursor = new HttpPaginationCursor(
        http, "https://example.invalid/players", Map.of(), "", PROTOCOL, Duration.ofSeconds(30), () -> {});
    ExecutorService executor = Executors.newFixedThreadPool(2);
    AtomicReference<Object> published = new AtomicReference<>();
    try {
      assertThat(cursor.next()).containsEntry("id", 1); // page 1 is complete before the race
      Future<Throwable> read = executor.submit(() -> {
        try {
          published.set(cursor.next());
          return null;
        } catch (Throwable failure) {
          return failure;
        }
      });
      assertThat(preparing.await(2, TimeUnit.SECONDS))
          .as("pre-subscription URL preparation reached").isTrue();
      assertThat(subscriptions.get()).isEqualTo(beforeClose);
      executor.submit(cursor::close).get(300, TimeUnit.MILLISECONDS); // close must not block on prep
      assertThat(subscriptions.get())
          .as("close returned before the preparation was released").isEqualTo(beforeClose);
      finishPreparation.countDown();
      assertThat(read.get(2, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
      assertThat(published.get()).as("no row was published").isNull();
      assertThatThrownBy(cursor::next).isInstanceOf(IllegalStateException.class);
      assertThat(subscriptions.get())
          .as("completed close must prevent the still-unsubscribed GET")
          .isEqualTo(beforeClose);
    } finally {
      finishPreparation.countDown(); // free a still-parked preparation, if any
      cursor.close();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }
}
