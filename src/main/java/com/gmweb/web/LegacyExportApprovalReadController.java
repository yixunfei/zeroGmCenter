package com.gmweb.web;

import com.gmweb.service.LegacyExportApprovalReadService;
import com.gmweb.service.LegacyExportApprovalReadViews.Detail;
import com.gmweb.service.LegacyExportApprovalReadViews.Page;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class LegacyExportApprovalReadController extends LegacyExportApprovalReadControllerBoundary {
  private final LegacyExportApprovalReadService service;
  public LegacyExportApprovalReadController(LegacyExportApprovalReadService service, LegacyExportApprovalReadErrorMapper mapper) {
    super(mapper); this.service = service;
  }
  @GetMapping("/api/legacy-export-approvals/pending")
  public ApiResponse<Page> pending(Authentication authentication, HttpServletRequest request) throws IOException {
    return ApiResponse.ok(service.pending(authentication, LegacyExportApprovalReadRequest.observe(request)));
  }
  @GetMapping("/api/legacy-export-approvals/items/{exportId}")
  public ApiResponse<Detail> detail(Authentication authentication, @PathVariable String exportId, HttpServletRequest request)
      throws IOException {
    return ApiResponse.ok(service.detail(authentication, exportId, LegacyExportApprovalReadRequest.observe(request)));
  }
}
