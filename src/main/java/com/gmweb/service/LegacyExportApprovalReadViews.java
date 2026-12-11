package com.gmweb.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** Public read projections. Their fields are deliberately independent of persistence entities. */
public final class LegacyExportApprovalReadViews {
  private LegacyExportApprovalReadViews() {}

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Page(List<Item> items, boolean hasMore, Long nextAfterId, Instant observationTime) {
    public Page { items = List.copyOf(items); }
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Item(long exportId, String requestedBy, String status, String approvalState,
      Instant createdAt, Instant approvalDecidedAt, Instant approvalValidUntil,
      boolean manualReviewRequired, Schedule schedule) {
    public Item { Objects.requireNonNull(schedule); }
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Detail(long exportId, String requestedBy, String status, String approvalState,
      Instant createdAt, Instant approvalDecidedAt, Instant approvalValidUntil,
      boolean manualReviewRequired, Schedule schedule, Instant observationTime) {
    public Detail { Objects.requireNonNull(schedule); }
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record ScheduleSummary(long exportId, String status, String approvalState,
      Instant createdAt, Instant approvalDecidedAt, Instant approvalValidUntil,
      boolean manualReviewRequired, Schedule schedule, Instant observationTime) {
    public ScheduleSummary { Objects.requireNonNull(schedule); }
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Schedule(String linkState, String reasonCode, Long runId, String parentStatus) {}
}
