package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.jdbc.JdbcConnector;
import com.gmweb.model.DataSource;
import com.gmweb.queryexecution.ExecutionPermits;
import com.gmweb.security.BackgroundExecutionContext;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataAccessPreviewPermitsTest {
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void reusesFieldsOnlyForTheSameSessionAfterTheSecondLease(boolean sameSession) throws Exception {
    var connections = mock(DataConnectionService.class);
    var source = new DataSource();
    var settings = mock(ConnectionSettings.class);
    when(connections.require(1)).thenReturn(source);
    when(connections.settings(source)).thenReturn(settings);
    when(settings.databaseType()).thenReturn(ConnectorType.MYSQL);
    var probeLease = mock(ConnectorSessions.Lease.class);
    var executionLease = mock(ConnectorSessions.Lease.class);
    var inspected = mock(DataConnector.Session.class);
    var executable = sameSession ? inspected : mock(DataConnector.Session.class);
    when(probeLease.session()).thenReturn(inspected);
    when(executionLease.session()).thenReturn(executable);
    when(connections.lease(1)).thenReturn(probeLease, executionLease);
    var fields = List.of(new Field("id", ValueType.INTEGER, false));
    when(inspected.fields("db", "players")).thenReturn(fields);
    var request = new ReadRequest("db", "players", List.of("id"), List.of(), List.of(), 20);
    var result = new ReadResult(fields, List.of(Map.of("id", 15)), false, "COMPLETE", 0);
    when(executable.readPreview(request, fields)).thenReturn(result);
    when(executable.read(request)).thenReturn(result);
    var access = new DataAccessService(connections, null, null, mock(com.gmweb.service.AuditService.class),
        new ConnectorCatalog(List.of(new JdbcConnector(ConnectorType.MYSQL))), new ExecutionPermits());

    try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
      assertThat(access.read(1, request, "owner").rows()).containsExactlyElementsOf(result.rows());
    }
    verify(connections, times(2)).lease(1);
    verify(inspected).fields("db", "players");
    verify(probeLease).close();
    verify(executionLease).close();
    if (sameSession) {
      verify(inspected).readPreview(request, fields);
      verify(inspected, never()).read(request);
    } else {
      verify(executable).read(request);
      verify(executable, never()).readPreview(request, fields);
    }
  }

  @Test void previewSharesTheAccountBudgetAndReleasesOnInvalidFields() throws Exception {
    var permits = new ExecutionPermits();
    var connections = mock(DataConnectionService.class);
    var source = new DataSource();
    var settings = mock(ConnectionSettings.class);
    when(connections.require(1)).thenReturn(source);
    when(connections.settings(source)).thenReturn(settings);
    when(settings.databaseType()).thenReturn(ConnectorType.MYSQL);
    var lease = mock(ConnectorSessions.Lease.class);
    var session = mock(DataConnector.Session.class);
    when(connections.lease(1)).thenReturn(lease);
    when(lease.session()).thenReturn(session);
    when(session.fields("db", "players")).thenReturn(List.of(new Field("id", ValueType.INTEGER, false)));
    var access = new DataAccessService(connections, null, null, null,
        new ConnectorCatalog(List.of(new JdbcConnector(ConnectorType.MYSQL))), permits);
    var invalid = new ReadRequest("db", "players", List.of("unknown"), List.of(), List.of(), 20);

    try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
      var first = permits.acquire();
      var second = permits.acquire();
      var third = permits.acquire();
      var fourth = permits.acquire();
      try {
        assertThatThrownBy(() -> access.read(1, invalid, "owner"))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("并发");
        verify(connections, never()).lease(1);
        fourth.run();

        for (int attempt = 0; attempt < 2; attempt++) {
          assertThatThrownBy(() -> access.read(1, invalid, "owner"))
              .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unknown");
        }
        verify(lease, times(2)).close();
        verify(session, never()).read(invalid);
      } finally {
        fourth.run();
        third.run();
        second.run();
        first.run();
      }
    }
  }
}
