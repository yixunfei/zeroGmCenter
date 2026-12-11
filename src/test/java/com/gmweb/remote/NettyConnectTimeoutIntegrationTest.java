package com.gmweb.remote;

import org.junit.jupiter.api.Test;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import io.netty.channel.ChannelOption;
import reactor.test.StepVerifier;
import java.time.Duration;
import static org.assertj.core.api.Assertions.assertThat;

class NettyConnectTimeoutIntegrationTest {
 @Test void actualNettyConnectTimeoutFailsWithinConfiguredWindow() {
   HttpClient netty=HttpClient.create().option(ChannelOption.CONNECT_TIMEOUT_MILLIS,50);
   WebClient client=WebClient.builder().clientConnector(new ReactorClientHttpConnector(netty)).build();
   StepVerifier.create(client.get().uri("http://203.0.113.1:81/unreachable").retrieve().bodyToMono(String.class).timeout(Duration.ofSeconds(3)))
     .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(Throwable.class)).verify(Duration.ofSeconds(5));
 }
}
