package com.gmweb.questions;

import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class DashboardContract {
  private DashboardContract() {}
  /** Per-card override of the pinned query's parameters; only declared filter fields and scope keys are accepted. */
  public record CardParams(Map<String, Object> filters, Map<String, Object> context) {}
  public record CardForm(@NotBlank @Size(max = 160) String title, @Positive long questionId,
      CardParams params, @NotNull @Valid QuestionContract.Visualization visualization) {}
  public record Form(@NotBlank @Size(max = 160) String name, @Size(max = 500) String description,
      @Positive long gameId, @NotNull QuestionContract.Visibility visibility, Long teamId, @Min(0) long version,
      @Valid List<@Valid CardForm> cards) {}
  /**
   * Per-card disclosure state. READABLE exposes full metadata; FORBIDDEN and DELETED are safe
   * placeholders where every name, field, id and parameter stays null — editing a board never
   * grants the right to read its cards' queries.
   */
  public enum CardState { READABLE, FORBIDDEN, DELETED }
  public record CardView(long id, int position, CardState state, String title, Long questionId, Long questionVersion,
      String questionName, QuestionContract.Visualization visualization, CardParams params, Long latestVersion,
      Map<String, String> metricLabels) {}
  public record View(long id, long gameId, String name, String description, String owner, QuestionContract.Visibility visibility,
      Long teamId, long version, boolean editable, List<CardView> cards, Instant updatedAt) {}
  public record Catalog(List<View> items, int page, boolean hasMore) {}
  /** TIMEOUT means the platform gave up waiting; the remote query itself may still be running. */
  public enum CardStatus { OK, FORBIDDEN, DRIFTED, DELETED, FAILED, TIMEOUT }
  public record CardResult(long cardId, int position, CardStatus status, ReadResult result, String reason, Long latestVersion) {}
  /** Identifies the board snapshot that was used to execute the cards. */
  public record RefreshResult(long gameId, long version, List<CardResult> cards) {}
  public record CardDetails(@NotNull @Min(0) Long version,
      @NotNull @Size(min = 1, max = 3) Map<@NotBlank @Size(max = 100) String, Object> group,
      @Size(max = 84) String drilldownToken) {}
  /** Real reference counts of a saved question; delete protection and the UI preview share this truth. */
  public record QuestionReferences(long dashboards, long cards, long activeSchedules) {
    public boolean hasAny() { return cards > 0 || activeSchedules > 0; }
    public String summary() {
      var parts = new java.util.ArrayList<String>(2);
      if (cards > 0) parts.add(dashboards + " 个看板的 " + cards + " 张卡片");
      if (activeSchedules > 0) parts.add(activeSchedules + " 个活动定时计划");
      return String.join("、", parts);
    }
  }
}
