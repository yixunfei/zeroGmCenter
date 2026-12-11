package com.gmweb.service;

import static com.gmweb.service.LegacyExportDownloadPolicyException.Reason.DOWNLOAD_REVALIDATION_DENIED;

import com.gmweb.security.AuthorizationService;
import com.gmweb.security.AuthorizationService.DownloadSubjectOutcome;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportDownloadFactsService.VerifiedFacts;
import java.util.Objects;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Subject-only prerequisite for future P; success says nothing about token, job or policy. */
@Service
public class LegacyExportDownloadSubjectService {
  private final AuthorizationService authorization;

  public LegacyExportDownloadSubjectService(AuthorizationService authorization) {
    this.authorization = authorization;
  }

  /** Joins future P using REQUIRED; no context switching, cached decisions or success effects. */
  @Transactional(readOnly = true)
  public void review(long tenantId, VerifiedFacts verified) {
    if (tenantId <= 0 || !Objects.equals(TenantContext.get(), tenantId) || verified == null
        || verified.facts().identity().tenantId() != tenantId) throw denied();
    var outcome = authorization.resolveLegacyDownloadPermission(tenantId,
        SecurityContextHolder.getContext().getAuthentication(), verified.facts().scope());
    if (outcome != DownloadSubjectOutcome.COVERED) throw denied();
  }

  private static LegacyExportDownloadPolicyException denied() {
    return new LegacyExportDownloadPolicyException(DOWNLOAD_REVALIDATION_DENIED);
  }
}
