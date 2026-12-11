package com.gmweb.remote;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.HttpMethod;
import io.netty.channel.ChannelOption;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.util.retry.Retry;
import javax.crypto.Mac; import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets; import java.time.Duration; import java.util.*; import java.net.*;

@Service
public class RemoteHttpClient {
  private final WebClient client;
  private final WebClient deliveryClient;
  private final int retries; private final Duration delay; private final Duration timeout; private final String secret; private final RemoteUrlPolicy urlPolicy;
  @Autowired
  public RemoteHttpClient(WebClient.Builder builder, @Value("${remote.retry-count:2}") int retries,
      @Value("${remote.retry-delay:100}") long delay, @Value("${remote.read-timeout:5000}") long timeout,
      @Value("${remote.signing-secret:}") String secret, RemoteUrlPolicy urlPolicy,
      @Value("${remote.connect-timeout:3000}") int connectTimeout) {
    client = builder.build();
    // Reactor Netty can retry a closed connection and follow configured redirects on its own.
    deliveryClient = builder.clone().clientConnector(new ReactorClientHttpConnector(HttpClient.create()
        .disableRetry(true).followRedirect(false).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeout))).build();
    this.retries = retries;
    this.delay = Duration.ofMillis(delay);
    this.timeout = Duration.ofMillis(timeout);
    this.secret = secret;
    this.urlPolicy = urlPolicy;
  }
  public RemoteHttpClient(WebClient.Builder builder, int retries, long delay, long timeout, String secret,
      RemoteUrlPolicy urlPolicy) {
    this(builder, retries, delay, timeout, secret, urlPolicy, 3000);
  }
  public RemoteHttpClient(WebClient.Builder builder,int retries,long delay,String secret){this(builder,retries,delay,5000,secret,new RemoteUrlPolicy(false));}
  public RemoteHttpClient(WebClient.Builder builder,int retries,long delay,long timeout,String secret){this(builder,retries,delay,timeout,secret,new RemoteUrlPolicy(false));}
  public RemoteHttpClient(WebClient.Builder builder,int retries,long delay,long timeout,String secret,boolean allowPrivate){this(builder,retries,delay,timeout,secret,new RemoteUrlPolicy(allowPrivate));}
  public <T> Mono<T> get(String url,Class<T> type){urlPolicy.validate(url);return request(client.get().uri(url),type);}
  public <T> Mono<T> post(String url,Object body,Class<T> type){return post(url,body,Map.of(),type);}
  public <T> Mono<T> post(String url,Object body,Map<String,String> headers,Class<T> type){urlPolicy.validate(url);var h=new HashMap<>(headers);h.putIfAbsent("X-Idempotency-Key",UUID.randomUUID().toString());if(!secret.isBlank())h.put("X-Signature",sign(String.valueOf(body)));return request(client.post().uri(url).headers(x->h.forEach(x::set)).bodyValue(body),type);}
  /** Resolves a trusted, configured destination under the same policy used for sending. */
  public String controlledEndpoint(String url) { return urlPolicy.validate(url).toString(); }

  /** Controlled dynamic request surface: method and destination are selected by trusted server code. */
  public <T> Mono<T> requestControlled(String method,String url,Map<String,String> headers,Object body,Class<T> type) {
    return requestControlledOnce(method, url, headers, body, type)
        .retryWhen(Retry.backoff(retries, delay).filter(e -> e instanceof RemoteHttpException r && r.status >= 500));
  }

  /** Sends one request. Callers handling side effects own the outcome and retry policy. */
  public <T> Mono<T> requestControlledOnce(String method,String url,Map<String,String> headers,Object body,Class<T> type) {
    return exchange(client, method, url, headers, body, type, false);
  }

  public <T> Mono<T> requestForReceipt(String method, String url, Map<String, String> headers, Object body, Class<T> type) {
    return exchange(client, method, url, headers, body, type, true);
  }

  public <T> Mono<T> requestForDelivery(String method, String url, Map<String, String> headers, Object body, Class<T> type) {
    return exchange(deliveryClient, method, url, headers, body, type, true);
  }

  private <T> Mono<T> exchange(WebClient transport, String method, String url, Map<String,String> headers, Object body,
      Class<T> type, boolean requireSuccess) {
    HttpMethod httpMethod;
    try { httpMethod = switch (method == null ? "" : method.toUpperCase(Locale.ROOT)) {
      case "GET" -> HttpMethod.GET; case "POST" -> HttpMethod.POST; case "PUT" -> HttpMethod.PUT;
      case "PATCH" -> HttpMethod.PATCH; case "DELETE" -> HttpMethod.DELETE; default -> null;
    }; } catch (Exception ignored) { httpMethod = null; }
    if (httpMethod == null || !Set.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE).contains(httpMethod)) {
      throw new IllegalArgumentException("Dynamic method is not allowed");
    }
    URI endpoint = urlPolicy.validate(url);
    var h = new HashMap<>(headers == null ? Map.of() : headers);
    h.putIfAbsent("X-Idempotency-Key", UUID.randomUUID().toString());
    if (!secret.isBlank()) h.put("X-Signature", sign(String.valueOf(body)));
    var builder = transport.method(httpMethod).uri(endpoint).headers(x -> h.forEach(x::set));
    WebClient.RequestHeadersSpec<?> request = body == null || httpMethod == HttpMethod.GET || httpMethod == HttpMethod.DELETE
        ? builder : builder.bodyValue(body);
    return request.exchangeToMono(response -> {
      if (response.statusCode().isError() || (requireSuccess && !response.statusCode().is2xxSuccessful()))
        return response.releaseBody().then(Mono.error(new RemoteHttpException(response.statusCode().value())));
      return response.bodyToMono(byte[].class).defaultIfEmpty(new byte[0]).flatMap(b -> {
        if (b.length > 1024 * 1024) return Mono.error(new IllegalArgumentException("Remote response body is too large"));
        if (b.length == 0 || type == Void.class) return Mono.empty();
        try { return Mono.justOrEmpty(new com.fasterxml.jackson.databind.ObjectMapper().readValue(b, type)); } catch (Exception e) { return Mono.error(e); }
      });
    }).timeout(timeout);
  }
  /**
   * Read-only controlled GET for protocols that must inspect status, Retry-After and body size
   * (e.g. bounded pagination). Validates the destination with the same URL policy as every other
   * request, enforces the same per-response body cap, and performs NO internal retry: callers own
   * bounded, budget-counted retry decisions for side-effect-free reads only.
   */
  public Mono<ControlledGet> getControlled(String url,Map<String,String> headers,java.time.Duration timeout){
    URI endpoint = urlPolicy.validate(url);
    var h = new HashMap<>(headers == null ? Map.<String,String>of() : headers);
    return client.get().uri(endpoint).headers(x -> h.forEach(x::set)).exchangeToMono(response ->
      response.bodyToMono(byte[].class).defaultIfEmpty(new byte[0]).flatMap(b -> {
        if (b.length > 1024 * 1024) return Mono.error(new IllegalArgumentException("Remote response body is too large"));
        return Mono.just(new ControlledGet(response.statusCode().value(), response.headers().asHttpHeaders().getFirst("Retry-After"), b));
      })).timeout(timeout);
  }
  /** Raw outcome of one controlled GET: status, optional Retry-After header, body bytes. */
  public record ControlledGet(int status, String retryAfter, byte[] body) {}
  private <T> Mono<T> request(WebClient.RequestHeadersSpec<?> req,Class<T> type){return req.retrieve().onStatus(HttpStatusCode::isError,r->r.bodyToMono(String.class).defaultIfEmpty("").flatMap(b->Mono.error(new RemoteHttpException(r.statusCode().value())))).bodyToMono(type).timeout(timeout).retryWhen(Retry.backoff(retries,delay).filter(e->e instanceof RemoteHttpException r && r.status>=500));}
  private String sign(String value){try{var m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return Base64.getEncoder().encodeToString(m.doFinal(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
  public static class RemoteHttpException extends RuntimeException {public final int status; public RemoteHttpException(int s){super("Remote service returned "+s);status=s;}}
}
