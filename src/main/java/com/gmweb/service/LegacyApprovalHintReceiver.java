package com.gmweb.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** Future observer boundary. Deliberately consumes no marker, audit or network today. */
@Service
public class LegacyApprovalHintReceiver {
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void committed(LegacyApprovalHint hint) { }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void pending(LegacyApprovalPendingObservation request) { }
}
