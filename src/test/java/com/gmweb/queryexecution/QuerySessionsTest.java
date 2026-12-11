package com.gmweb.queryexecution;
import com.gmweb.datasource.ConnectionFailure;
import com.gmweb.datasource.PaginationBudgetFailure;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.service.AuditService;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QuerySessionsTest {
  @Test void closingSessionsDuringCursorSetupRefusesDispatch() {
    var factory = mock(DatasetStreamFactory.class);
    var sessions = new QuerySessions(factory, mock(AuditService.class));
    when(factory.open(anyLong(), any(), any(), any())).thenAnswer(call -> {
      sessions.shutdown();
      call.<Runnable>getArgument(3).run();
      throw new AssertionError("Closed session reached dispatch");
    });
    var request = new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);
    try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
      assertThatThrownBy(() -> sessions.open(1, request, null, () -> {}))
          .isInstanceOf(IllegalStateException.class).hasMessage("查询会话已过期");
    }
  }

  @Test void retriesReplaySamePageWithFreshAuthorizationAndCannotCrossOwners() throws Exception {
    var factory = mock(DatasetStreamFactory.class); var stream = mock(DatasetStream.class);
    when(factory.open(anyLong(), any(), any(), any())).thenReturn(stream);
    var batch = new DatasetStream.Batch(List.of(), List.of(Map.of("name", "A")), true, "native cursor");
    when(stream.next(20, 100000)).thenReturn(batch);
    var sessions = new QuerySessions(factory, mock(AuditService.class)); String token;
    try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
      var first = sessions.open(1, new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20), null, () -> {});
      token = first.cursor(); assertThat(sessions.next(token, 0)).isEqualTo(first); verify(stream).next(20, 100000);
      assertThat(sessions.next(token, 1).returnedRows()).isEqualTo(2);
    }
    try (var context = new BackgroundExecutionContext(1L, 1L, null, "someone-else")) {
      assertThatThrownBy(() -> sessions.next(token, 1)).isInstanceOf(AccessDeniedException.class);
      assertThatThrownBy(() -> sessions.close(token)).isInstanceOf(AccessDeniedException.class);
    }
    try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
      doThrow(new AccessDeniedException("revoked")).when(stream).validate();
      assertThatThrownBy(() -> sessions.next(token, 1)).isInstanceOf(AccessDeniedException.class);
      verify(stream).close();
    }
  }

  @Test void twoConcurrentClosesReleaseTheSessionAndRecordItsCloseOnce() throws Exception {
    var factory = mock(DatasetStreamFactory.class);
    var stream = mock(DatasetStream.class);
    when(factory.open(anyLong(), any(), any(), any())).thenReturn(stream);
    when(stream.next(20, 100000))
        .thenReturn(new DatasetStream.Batch(List.of(), List.of(Map.of("name", "A")), true, "native cursor"));
    var audit = mock(AuditService.class);
    var sessions = new QuerySessions(factory, audit);
    var request = new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);
    String token;
    try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
      token = sessions.open(1, request, null, () -> {}).cursor();
    }

    var bothHaveTheEntry = new CountDownLatch(2);
    var authentication = mock(Authentication.class);
    when(authentication.isAuthenticated()).thenReturn(true);
    when(authentication.getName()).thenAnswer(ignored -> {
      bothHaveTheEntry.countDown();
      assertThat(bothHaveTheEntry.await(5, TimeUnit.SECONDS)).isTrue();
      return "owner";
    });
    Callable<Void> close = () -> {
      try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
        SecurityContextHolder.getContext().setAuthentication(authentication);
        sessions.close(token);
        return null;
      }
    };
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first = executor.submit(close);
      var second = executor.submit(close);
      first.get(10, TimeUnit.SECONDS);
      second.get(10, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    verify(audit).record("owner", "DATASET_CURSOR_CLOSED", "query", "returnedRows=1");
    verify(stream).close();
    try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
      assertThatThrownBy(() -> sessions.next(token, 1))
          .isInstanceOf(IllegalStateException.class).hasMessageContaining("查询会话已关闭或过期");
    }
  }

  @Test void closingDuringReplayValidationWithholdsTheCachedPage() throws Exception {
    var factory = mock(DatasetStreamFactory.class);
    var stream = mock(DatasetStream.class);
    when(factory.open(anyLong(), any(), any(), any())).thenReturn(stream);
    var batch = new DatasetStream.Batch(List.of(), List.of(Map.of("name", "A")), true, "native cursor");
    when(stream.next(20, 100000)).thenReturn(batch);
    var sessions = new QuerySessions(factory, mock(AuditService.class));
    var request = new PreviewRequest(new Context(null, null, null, null),
        List.of("name"), List.of(), List.of(), 20);
    try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
      var first = sessions.open(1, request, null, () -> {});
      doAnswer(call -> {
        sessions.close(first.cursor());
        return null;
      }).when(stream).validate();

      assertThatThrownBy(() -> sessions.next(first.cursor(), 0))
          .isInstanceOf(IllegalStateException.class).hasMessageContaining("已关闭");
      verify(stream).next(20, 100000);
      verify(stream).close();
    }
  }

  /**
   * H03-UI-BUDGET-01: a registered pagination budget keeps its trusted, safe reason through the
   * session boundary (it must not surface as a connection failure), and the failed next releases
   * the session exactly once — a later next reports the closed session instead of re-entering.
   */
  @Test void registeredPaginationBudgetFailureKeepsItsReasonAndReleasesTheSessionExactlyOnce() throws Exception {
    var factory = mock(DatasetStreamFactory.class); var stream = mock(DatasetStream.class);
    when(factory.open(anyLong(), any(), any(), any())).thenReturn(stream);
    var batch = new DatasetStream.Batch(List.of(), List.of(Map.of("name", "A")), true, "HTTP 逐页分页读取");
    when(stream.next(20, 100000))
        .thenReturn(batch)
        .thenThrow(new PaginationBudgetFailure("超过总请求数预算，连续读取终止；可调整登记预算或缩小范围后重试"));
    var sessions = new QuerySessions(factory, mock(AuditService.class));
    try (var context = new BackgroundExecutionContext(1L, 1L, null, "owner")) {
      var first = sessions.open(1, new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20), null, () -> {});
      String token = first.cursor();
      assertThatThrownBy(() -> sessions.next(token, 1))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("总请求数预算")
          .hasMessageContaining("调整登记")
          .isNotInstanceOf(ConnectionFailure.class);
      verify(stream, times(1)).close(); // released by the failed next, not by a test cleanup
      assertThatThrownBy(() -> sessions.next(token, 1))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭或过期");
      verify(stream, times(1)).close(); // still exactly once
    }
  }
}
