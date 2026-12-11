package com.gmweb.questions;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.RoutingContextService;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;

/** Constructor bounds for refresh time limits, and executor release on application shutdown. */
class DashboardRefreshLimitsTest {

  private DashboardService service(DashboardRepository boards, DashboardCardRepository cards,
      int concurrency, int activeRefreshes, int cardTimeout, int totalTimeout) {
    return new DashboardService(boards, cards, mock(DatasetQuestionRepository.class), mock(QuestionAccess.class),
        mock(DatasetQueryPlanner.class), mock(QuestionCardRunner.class), mock(RoutingContextService.class),
        mock(RoutingJson.class), mock(AuditService.class), concurrency, activeRefreshes, 12, cardTimeout, totalTimeout);
  }

  @Test void constructorRejectsTimeLimitsOutsideTheirBounds() {
    var boards = mock(DashboardRepository.class);
    var cards = mock(DashboardCardRepository.class);
    assertThatIllegalArgumentException().isThrownBy(() -> service(boards, cards, 0, 8, 30, 120));
    assertThatIllegalArgumentException().isThrownBy(() -> service(boards, cards, 65, 8, 30, 120));
    assertThatIllegalArgumentException().isThrownBy(() -> service(boards, cards, 4, 0, 30, 120));
    assertThatIllegalArgumentException().isThrownBy(() -> service(boards, cards, 4, 65, 30, 120));
    assertThatIllegalArgumentException().isThrownBy(() -> service(boards, cards, 4, 8, 0, 120));
    assertThatIllegalArgumentException().isThrownBy(() -> service(boards, cards, 4, 8, 301, 301));
    assertThatIllegalArgumentException().isThrownBy(() -> service(boards, cards, 4, 8, 30, 29));
    assertThatIllegalArgumentException().isThrownBy(() -> service(boards, cards, 4, 8, 300, 1801));
    assertThatCode(() -> service(boards, cards, 4, 8, 30, 120)).doesNotThrowAnyException();
    assertThatCode(() -> service(boards, cards, 4, 1, 1, 1)).doesNotThrowAnyException();
  }

  @Test void shutdownReleasesTheExecutorAndRefusesFurtherRefreshes() throws Exception {
    DashboardRepository boards = mock(DashboardRepository.class);
    DashboardCardRepository cards = mock(DashboardCardRepository.class);
    Dashboard board = new Dashboard();
    board.setTenantId(1L); board.setGameId(1L); board.setId(5L);
    when(boards.findByTenantIdAndId(1L, 5L)).thenReturn(Optional.of(board));
    DashboardCard card = new DashboardCard();
    card.setTenantId(1L); card.setDashboardId(5L); card.setQuestionId(9L); card.setPosition(0);
    when(cards.findByTenantIdAndDashboardIdOrderByPositionAscIdAsc(1L, 5L)).thenReturn(List.of(card));
    DashboardService subject = service(boards, cards, 2, 8, 30, 120);
    subject.shutdown();
    TenantContext.set(1L);
    try {
      // A rejected submission proves the worker pool was really released, not merely idle.
      assertThatThrownBy(() -> subject.refresh(5L, "tester")).isInstanceOf(RejectedExecutionException.class);
    } finally {
      TenantContext.clear();
    }
  }
}
