package com.gmweb.service;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:analytics-regression;MODE=MySQL;DB_CLOSE_DELAY=-1")
class AnalyticsRegressionTest {
  @Autowired AnalyticsService analytics;
  @Autowired PlayerEventRepository events;
  @Autowired PaymentTransactionRepository payments;
  private final LocalDate from = LocalDate.of(2026, 8, 1);

  @BeforeEach void seed() {
    events.deleteAll();
    payments.deleteAll();
    TenantContext.set(1L);
    event("a", 0, "web");
    event("b", 0, "web");
    event("a", 1, "web");
    event("a", 1, "web");
    event("old", -1, "web");
    event("old", 1, "web");
    event("mobile", 0, "mobile");
    payment("a", 0, "10", "SUCCESS");
    payment("a", 1, "5", "PAID");
    payment("b", 1, "20", "FAILED");
  }

  @AfterEach void clearTenant() { TenantContext.clear(); }

  @Test void revenueTrendContainsAmountsAndExcludesFailedPayments() {
    Map<String, Object> revenue = analytics.revenue(from, from.plusDays(2), "day", "web", null);
    assertThat((Map<?, ?>) revenue.get("dailyRevenue")).isEqualTo(Map.of(
        from.toString(), new BigDecimal("10.0000"),
        from.plusDays(1).toString(), new BigDecimal("5.0000")));
    assertThat((BigDecimal) revenue.get("revenue")).isEqualByComparingTo("15");
  }

  @Test void cohortUsesFirstActivityAndCountsReturningPlayersOnce() {
    var result = analytics.cohort(from, from.plusDays(2), "web", null);
    List<Map<String, Object>> matrix = (List<Map<String, Object>>) result.get("matrix");
    assertThat(matrix).hasSize(1);
    assertThat(((Number) matrix.get(0).get("size")).longValue()).isEqualTo(2);
    assertThat(matrix.get(0).get("D1")).isEqualTo(0.5);
    assertThat(analytics.retention(from, from.plusDays(2), "web", null).get("D1")).isEqualTo(0.5);
  }

  @Test void arpuUsesTheRequestedActivePopulationAndFilters() {
    assertThat((BigDecimal) analytics.monetization(from, from.plusDays(2), "web", null).get("arpu"))
        .isEqualByComparingTo("5");
  }

  private void event(String player, int day, String channel) {
    PlayerEvent event = new PlayerEvent();
    event.setPlayerId(player);
    event.setEventName("login");
    event.setEventTime(from.plusDays(day).atTime(12, 0));
    event.setChannel(channel);
    events.save(event);
  }

  private void payment(String player, int day, String amount, String status) {
    PaymentTransaction payment = new PaymentTransaction();
    payment.setTransactionId(UUID.randomUUID().toString());
    payment.setPlayerId(player);
    payment.setAmount(new BigDecimal(amount));
    payment.setStatus(status);
    payment.setChannel("web");
    payment.setTransactionTime(from.plusDays(day).atTime(12, 0));
    payments.save(payment);
  }
}
