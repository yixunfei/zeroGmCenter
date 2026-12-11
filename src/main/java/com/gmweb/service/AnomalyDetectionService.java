package com.gmweb.service;

import com.gmweb.model.AuditLog;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Anomaly detection over the audit ledger (roadmap 4.8).
 *
 * <p>Signals are computed from tenant-scoped audit history: off-hours bulk activity,
 * unusually large exports, and sudden changes in permission-sensitive actions. Signals are
 * advisory — they surface for review and never block traffic by themselves.
 */
@Service
public class AnomalyDetectionService {
  private static final int NIGHT_START_HOUR = 22;
  private static final int NIGHT_END_HOUR = 6;
  private static final int BULK_ACTION_THRESHOLD = 25;
  private static final int EXPORT_THRESHOLD = 5;

  private final AuditLogRepository audits;

  public AnomalyDetectionService(AuditLogRepository audits) {
    this.audits = audits;
  }

  public record Signal(String type, String actor, String detail, int severity) {}

  public List<Signal> scan(int hours) {
    long tenant = TenantContext.require();
    Instant since = Instant.now().minus(Math.max(1, hours), ChronoUnit.HOURS);
    List<AuditLog> logs = audits.findByTenantIdOrderByCreatedAtDesc(tenant).stream()
        .filter(log -> log.getCreatedAt() != null && log.getCreatedAt().isAfter(since))
        .toList();
    Map<String, Integer> perActor = new LinkedHashMap<>();
    Map<String, Integer> nightActivity = new LinkedHashMap<>();
    Map<String, Integer> exports = new LinkedHashMap<>();
    Map<String, Integer> permissionChanges = new LinkedHashMap<>();
    for (AuditLog log : logs) {
      String actor = log.getOperator() == null ? "unknown" : log.getOperator();
      perActor.merge(actor, 1, Integer::sum);
      if (isNight(log.getCreatedAt())) nightActivity.merge(actor, 1, Integer::sum);
      String action = log.getAction() == null ? "" : log.getAction();
      if (action.contains("EXPORT")) exports.merge(actor, 1, Integer::sum);
      if (action.contains("ROLE") || action.contains("PERMISSION") || action.contains("ENTITLEMENT")
          || action.contains("LICENSE")) permissionChanges.merge(actor, 1, Integer::sum);
    }
    List<Signal> signals = new ArrayList<>();
    perActor.forEach((actor, count) -> {
      if (count >= BULK_ACTION_THRESHOLD)
        signals.add(new Signal("BULK_ACTIVITY", actor, count + " audited actions in the last " + hours + "h", 2));
    });
    nightActivity.forEach((actor, count) -> {
      if (count >= 5)
        signals.add(new Signal("OFF_HOURS_ACTIVITY", actor, count + " actions between 22:00 and 06:00", 3));
    });
    exports.forEach((actor, count) -> {
      if (count >= EXPORT_THRESHOLD)
        signals.add(new Signal("EXCESSIVE_EXPORT", actor, count + " export actions in the last " + hours + "h", 3));
    });
    permissionChanges.forEach((actor, count) -> {
      if (count >= 3)
        signals.add(new Signal("PERMISSION_ESCALATION", actor, count + " permission-sensitive actions", 4));
    });
    signals.sort(Comparator.comparingInt(Signal::severity).reversed().thenComparing(Signal::actor));
    return signals;
  }

  private boolean isNight(Instant when) {
    if (when == null) return false;
    int hour = when.atZone(java.time.ZoneOffset.UTC).getHour();
    return hour >= NIGHT_START_HOUR || hour < NIGHT_END_HOUR;
  }
}
