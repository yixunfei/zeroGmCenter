package com.gmweb.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.List;
import java.util.Set;

/** Internal authorization result, not a delivery plan or a validated target. */
public record LegacyApprovalRecipients(Status status, LegacyApprovalObservation observation,
    String revision, String contentVersion, boolean globalEnabled, boolean tenantEnabled,
    List<Reference> references) {
  public enum Status { ELIGIBLE, DISABLED, NO_ROUTE, ROUTE_INVALID, NO_RECIPIENT,
    ANCHOR_INVALID, PRECONDITION_NOT_MET, PREPARE_FAILED }
  public enum Group { REQUESTER, APPROVER, OPERATIONS }

  public LegacyApprovalRecipients {
    references = List.copyOf(references);
    if (references.size() > 100 || (status == Status.ELIGIBLE) != !references.isEmpty())
      throw new IllegalArgumentException("invalid recipient result");
  }

  /** Binding is internal only, for later version and ownership revalidation. */
  public record Reference(long tenantId, long userId, @JsonIgnore UnauthorisedApprovalRoute.Binding binding,
      Set<Group> groups, LegacyApprovalEvent.Entry entry) {
    public Reference {
      groups = Set.copyOf(groups);
      if (binding == null || binding.tenantId() != tenantId || binding.userId() != userId
          || groups.isEmpty() || entry == null) throw new IllegalArgumentException("invalid reference");
    }
    @Override public String toString() {
      return "RecipientReference[tenantId=" + tenantId + ", userId=" + userId
          + ", groups=" + groups + ", entry=" + entry + "]";
    }
  }

  @Override public String toString() {
    return "LegacyApprovalRecipients[status=" + status + ", references=" + references.size() + "]";
  }

  static LegacyApprovalRecipients closed(Status status) {
    return new LegacyApprovalRecipients(status, null, null, null, false, false, List.of());
  }
}
