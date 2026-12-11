package com.gmweb.service;

import static org.mockito.Mockito.*;

import com.gmweb.remote.RemoteHttpClient;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class OperationRemoteAdaptersTest {
  @Test void mailUsesTheDeliveryTransportWhileOtherOperationsKeepTheirExistingTransport() {
    var http = mock(RemoteHttpClient.class);
    var adapters = new OperationRemoteAdapters(http, "mail", "redeem", "announcement", "zone", "mutation");
    var body = Map.of("x", 1);
    when(http.post(anyString(), any(), anyMap(), eq(Map.class))).thenReturn(Mono.just(Map.of("ok", true)));
    when(http.requestForDelivery("POST", "mail", Map.of("X-Idempotency-Key", "id-mail"), body, Map.class))
        .thenReturn(Mono.just(Map.of("ok", true)));

    adapters.mail(body, "id-mail").block();
    adapters.redeem(body, "id-redeem").block();
    adapters.announcement(body, "id-ann").block();
    adapters.zone(body, "id-zone").block();
    adapters.mutation(body, "id-mut").block();

    verify(http).requestForDelivery("POST", "mail", Map.of("X-Idempotency-Key", "id-mail"), body, Map.class);
    verify(http).post(eq("redeem"), eq(body), anyMap(), eq(Map.class));
    verify(http).post(eq("announcement"), eq(body), anyMap(), eq(Map.class));
    verify(http).post(eq("zone"), eq(body), anyMap(), eq(Map.class));
    verify(http).post(eq("mutation"), eq(body), anyMap(), eq(Map.class));
    verifyNoMoreInteractions(http);
  }
}
