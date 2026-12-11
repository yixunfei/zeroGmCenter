package com.gmweb.web;

import com.gmweb.model.AuditLog;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** Tenant-scoped audit and dashboard endpoints, including the roadmap search filters. */
@RestController
@RequestMapping("/api")
public class AuditDashboardController {
  private final AuditService audit;
  private final MailRepository mails;
  private final AnnouncementRepository announcements;
  private final RedeemCodeRepository codes;
  private final ZoneRepository zones;
  private final com.gmweb.security.AuthorizationService authorization;

  public AuditDashboardController(AuditService audit, MailRepository mails, AnnouncementRepository announcements,
      RedeemCodeRepository codes, ZoneRepository zones, com.gmweb.security.AuthorizationService authorization) {
    this.audit = audit;
    this.mails = mails;
    this.announcements = announcements;
    this.codes = codes;
    this.zones = zones;
    this.authorization = authorization;
  }

  private void require(String permission) {
    authorization.require(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  @GetMapping("/audit-logs")
  public ApiResponse<List<AuditLog>> logs(@RequestParam(required = false) String actor,
      @RequestParam(required = false) String action, @RequestParam(required = false) String target,
      @RequestParam(required = false) String result, @RequestParam(required = false) String traceId) {
    require("audit:read");
    boolean filtered = StreamUtil.anyPresent(actor, action, target, result, traceId);
    return ApiResponse.ok(filtered ? audit.search(actor, action, target, result, traceId) : audit.all());
  }

  @GetMapping("/dashboard/summary")
  public ApiResponse<Map<String, Long>> summary() {
    require("dashboard:read");
    long tenant = TenantContext.get() == null ? 1L : TenantContext.require();
    return ApiResponse.ok(Map.of("mails", (long) mails.findByTenantId(tenant).size(),
        "announcements", (long) announcements.findByTenantId(tenant).size(),
        "redeemCodes", codes.findAll().stream().filter(x -> Long.valueOf(tenant).equals(x.getTenantId())).count(),
        "regions", (long) zones.findByTenantId(tenant).size(), "auditLogs", audit.count()));
  }

  private static final class StreamUtil {
    private StreamUtil() {}
    static boolean anyPresent(String... values) {
      return Arrays.stream(values).anyMatch(value -> value != null && !value.isBlank());
    }
  }
}
