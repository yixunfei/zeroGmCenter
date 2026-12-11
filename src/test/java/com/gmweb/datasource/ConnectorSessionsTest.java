package com.gmweb.datasource;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConnectorSessionsTest {
  @Test void configRetirementWaitsForInFlightRequestAndNextLeaseUsesNewClient() throws Exception {
    ConnectorSessions sessions = new ConnectorSessions();
    DataConnector.Session first = mock(DataConnector.Session.class), second = mock(DataConnector.Session.class);
    var lease = sessions.acquire("1:5:old", () -> first);
    sessions.invalidate(1, 5);
    verify(first, never()).close();
    var next = sessions.acquire("1:5:new", () -> second);
    assertThat(next.session()).isSameAs(second);
    lease.close(); lease.close();
    verify(first, times(1)).close();
    next.close(); sessions.shutdown();
    verify(second, times(1)).close();
  }
}
