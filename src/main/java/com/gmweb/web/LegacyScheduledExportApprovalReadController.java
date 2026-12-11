package com.gmweb.web;

import com.gmweb.service.LegacyExportApprovalReadService;
import com.gmweb.service.LegacyExportApprovalReadViews.ScheduleSummary;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class LegacyScheduledExportApprovalReadController extends LegacyExportApprovalReadControllerBoundary {
  private final LegacyExportApprovalReadService service;
  public LegacyScheduledExportApprovalReadController(LegacyExportApprovalReadService service, LegacyExportApprovalReadErrorMapper mapper) {
    super(mapper); this.service = service;
  }
  @GetMapping("/api/scheduled-jobs/{jobId}/runs/{runId}/export-approval")
  public ApiResponse<ScheduleSummary> schedule(Authentication authentication, @PathVariable String jobId,
      @PathVariable String runId, HttpServletRequest request) throws IOException {
    return ApiResponse.ok(service.schedule(authentication, jobId, runId, LegacyExportApprovalReadRequest.observe(request)));
  }
}
