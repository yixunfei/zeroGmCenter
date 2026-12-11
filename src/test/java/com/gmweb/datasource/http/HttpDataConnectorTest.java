package com.gmweb.datasource.http;

import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.RemoteConnection;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.service.SecretProvider;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class HttpDataConnectorTest {
  @Test
  void discoversAndReadsAConfiguredResourceWithoutIgnoringUnsupportedFilters() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      for (int i = 0; i < 2; i++)
        server.enqueue(new MockResponse().setBody("[{\"id\":1,\"name\":\"Ada\"}]").addHeader("Content-Type", "application/json"));
      RemoteConnection remote = new RemoteConnection();
      remote.setId(42L); remote.setTenantId(7L); remote.setBaseUrl(server.url("/").toString());
      remote.setAuthType("BEARER"); remote.setSecretReferenceId(3L); remote.setEnabled(true);
      RemoteConnectionRepository remotes = mock(RemoteConnectionRepository.class);
      when(remotes.findByTenantIdAndId(7L, 42L)).thenReturn(Optional.of(remote));
      RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
      SecretProvider secrets = mock(SecretProvider.class);
      when(secrets.resolve(7L, 3L)).thenReturn("fixture-token");
      ConnectionSettings settings = new ConnectionSettings(ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, 42L, 5);
      try (var session = new HttpDataConnector(remotes, http, secrets).open(settings, "", 7L)) {
        assertThat(session.probe().verification()).isEqualTo("CONFIGURATION_ONLY");
        assertThat(server.getRequestCount()).isZero();
        assertThat(session.fields("", "/players")).extracting(Field::name).containsExactly("id", "name");
        ReadResult result = session.read(new ReadRequest("", "/players", List.of("id", "name"), List.of(), List.of(), 20));
        assertThat(result.rows()).containsExactly(java.util.Map.of("id", 1, "name", "Ada"));
        assertThat(result.completeness()).isEqualTo("API_RESPONSE_ONLY");
        assertThatThrownBy(() -> session.read(new ReadRequest("", "/players", List.of("id"),
            List.of(new Filter("id", Operator.EQ, 1)), List.of(), 20)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("尚未配置服务端筛选");
      }
      var first = server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS);
      assertThat(first).isNotNull();
      assertThat(first.getPath()).isEqualTo("/players");
      assertThat(first.getHeader("Authorization")).isEqualTo("Bearer fixture-token");
      assertThat(server.getRequestCount()).isEqualTo(2);
    }
  }
}
