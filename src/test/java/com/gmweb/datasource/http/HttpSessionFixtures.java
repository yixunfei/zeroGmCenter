package com.gmweb.datasource.http;

import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataConnector;
import com.gmweb.model.RemoteConnection;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.service.SecretProvider;
import java.util.Optional;
import org.mockito.Mockito;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * Cross-package test fixture: builds a real {@link HttpDataSession} against an isolated
 * {@link MockPageApi} for test classes outside this package (the session class itself stays
 * package-private in production). The session is fully real — only the connection repository and
 * the secret provider are mocks, as in every pagination test here.
 */
public final class HttpSessionFixtures {
  private HttpSessionFixtures() {}

  /** A real, enabled HTTP session pointing at the given local page API. */
  public static DataConnector.Session realHttpSession(MockPageApi api) {
    return realHttpSession(api.baseUrl());
  }

  /** A real, enabled HTTP session pointing at the given local offset/limit API. */
  public static DataConnector.Session realHttpSession(MockOffsetApi api) {
    return realHttpSession(api.baseUrl());
  }

  /** A real, enabled HTTP session pointing at the given local cursor API. */
  public static DataConnector.Session realHttpSession(MockCursorApi api) {
    return realHttpSession(api.baseUrl());
  }

  private static DataConnector.Session realHttpSession(String baseUrl) {
    RemoteConnection remote = new RemoteConnection();
    remote.setName("real-chain-" + System.nanoTime());
    remote.setBaseUrl(baseUrl);
    remote.setAuthType("BEARER");
    remote.setSecretReferenceId(3L);
    remote.setEnabled(true);
    RemoteConnectionRepository remotes = Mockito.mock(RemoteConnectionRepository.class);
    Mockito.when(remotes.findByTenantIdAndId(7L, 42L)).thenReturn(Optional.of(remote));
    RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
    SecretProvider secrets = Mockito.mock(SecretProvider.class);
    Mockito.when(secrets.resolve(7L, 3L)).thenReturn("fixture-token");
    ConnectionSettings settings =
        new ConnectionSettings(ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, 42L, 5);
    return new HttpDataSession(settings, 7L, remotes, http, secrets);
  }
}
