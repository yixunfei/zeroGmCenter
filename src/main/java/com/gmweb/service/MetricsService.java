package com.gmweb.service;

import com.gmweb.security.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Business and SLO metrics (roadmap 4.9 / OPS-002).
 *
 * <p>The operator API shows a window per tenant. Micrometer keeps the process-wide series.
 */
@Service
public class MetricsService {
  private final MeterRegistry registry;
  private final Map<Long, MetricsWindow> windows = new ConcurrentHashMap<>();
  private final Map<String, Long> sloBudgetMillis = new ConcurrentHashMap<>();

  public MetricsService(MeterRegistry registry) {
    this.registry = registry;
    sloBudgetMillis.put("query.list", 500L);
    sloBudgetMillis.put("api.read", 500L);
    sloBudgetMillis.put("query.aggregate", 2000L);
    sloBudgetMillis.put("api.write", 1000L);
    sloBudgetMillis.put("task.status", 5000L);
  }

  public void increment(String name) {
    increment(name, 1);
  }

  public void increment(String name, long amount) {
    MetricsWindow window = currentWindow();
    if (window != null) window.counters.merge(name, amount, Long::sum);
    registry.counter("gmweb_" + name.replace('.', '_')).increment(amount);
  }

  public void recordQuery(boolean cacheHit, Duration elapsed) {
    increment(cacheHit ? "query.cache.hit" : "query.cache.miss");
    recordDuration("query.list", elapsed);
  }

  public void recordExport(boolean success, Duration elapsed) {
    increment(success ? "export.succeeded" : "export.failed");
    recordDuration("export.job", elapsed);
  }

  public void recordExportDownload() {
    increment("export.downloaded");
  }

  /**
   * One rejection series per fixed reason category. The category is a stable enum name chosen by
   * the HTTP adapter; tokens, ids, object keys, field names and users are never part of it.
   */
  public void recordExportDownloadRejected(String reason) {
    if (reason == null || reason.isBlank()) return;
    increment("export.download.rejected." + reason);
  }

  public void recordCommand(boolean success, Duration elapsed) {
    increment(success ? "command.succeeded" : "command.failed");
    recordDuration("command.execution", elapsed);
  }

  public void recordDiscardedCommandOutcome(Duration elapsed) {
    increment("command.outcome.discarded");
    recordDuration("command.execution", elapsed);
  }

  public void recordRateLimited(String bucket) {
    increment("ratelimit.rejected." + bucket);
  }

  public void recordDuration(String name, Duration elapsed) {
    long millis = Math.max(0, elapsed.toMillis());
    MetricsWindow window = currentWindow();
    if (window != null) window.timings.merge(name, new Timing(1, millis, millis), Timing::combine);
    Timer timer = registry.timer("gmweb_" + name.replace('.', '_'));
    timer.record(elapsed);
  }

  public Map<String, Object> snapshot(long tenantId) {
    MetricsWindow window = windows.get(tenantId);
    if (window == null) return Map.of("counters", Map.of(), "timings", Map.of());
    Map<String, Object> timings = new TreeMap<>();
    window.timings.forEach((name, sample) -> {
      Map<String, Object> timing = new java.util.LinkedHashMap<>();
      long average = sample.totalMs() / sample.count();
      timing.put("count", sample.count());
      timing.put("averageMs", average);
      timing.put("maxMs", sample.maxMs());
      Long budget = sloBudgetMillis.get(name);
      if (budget != null) {
        timing.put("sloMs", budget);
        timing.put("withinSlo", average <= budget);
      }
      timings.put(name, timing);
    });
    return Map.of("counters", new TreeMap<>(window.counters), "timings", timings);
  }

  public void reset(long tenantId) {
    windows.remove(tenantId);
  }

  private MetricsWindow currentWindow() {
    Long tenant = TenantContext.get();
    return tenant == null ? null : windows.computeIfAbsent(tenant, ignored -> new MetricsWindow());
  }

  private static final class MetricsWindow {
    private final Map<String, Long> counters = new ConcurrentHashMap<>();
    private final Map<String, Timing> timings = new ConcurrentHashMap<>();
  }

  private record Timing(long count, long totalMs, long maxMs) {
    Timing combine(Timing sample) {
      return new Timing(count + sample.count, totalMs + sample.totalMs, Math.max(maxMs, sample.maxMs));
    }
  }
}
