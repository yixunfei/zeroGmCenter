package com.gmweb.service;

import org.springframework.stereotype.Component;

@Component
public class LegacyApprovalHookDiagnostics {
  public void observeFailed(long tenantId) {
    org.slf4j.LoggerFactory.getLogger(getClass()).warn("EVENT_OBSERVE_FAILED tenantId={}", tenantId);
  }
}
