package com.gmweb.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Separate proxy suspends afterCommit resources and discards the local preparation. */
@Service
public class LegacyApprovalSourceBoundary {
  private final LegacyApprovalT1Coordinator coordinator;

  LegacyApprovalSourceBoundary(LegacyApprovalT1Coordinator coordinator) {
    this.coordinator = coordinator;
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void accept(LegacyApprovalSourcePermit permit) {
    coordinator.prepare(permit);
  }
}
