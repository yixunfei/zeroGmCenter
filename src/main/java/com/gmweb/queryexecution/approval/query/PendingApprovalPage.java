package com.gmweb.queryexecution.approval.query;

import java.util.List;

/**
 * pending 页外壳（R3 §2.4.3）：{@code items} + {@code hasMore} + {@code nextAfterId}。
 *
 * <p>没有 {@code total}；{@code nextAfterId} 只在 {@code hasMore=true} 时是最后返回行的 id，
 * 否则为 null（不保证下一次调用非空：行可能已被裁决/超时）。
 */
public record PendingApprovalPage(
    List<PendingApprovalView> items, boolean hasMore, Long nextAfterId) {

  public PendingApprovalPage {
    items = List.copyOf(items);
  }
}
