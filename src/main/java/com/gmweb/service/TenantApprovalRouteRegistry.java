package com.gmweb.service;

import static com.gmweb.service.UnauthorisedApprovalRoute.Error;
import static com.gmweb.service.UnauthorisedApprovalRoute.Status;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Publishes configuration candidates; no permission, endpoint, sender or tenant context dependency. */
@Component
public final class TenantApprovalRouteRegistry {
  public static final String FILE_PROPERTY = "app.legacy-approval-events.route-file";
  static final int MAX_REVISIONS = 128;
  private static final int MAX_PATH = 4096;
  private static final Logger LOG = LoggerFactory.getLogger(TenantApprovalRouteRegistry.class);
  private final TenantApprovalRouteConfigLoader loader = new TenantApprovalRouteConfigLoader();
  // Guarded by this; history survives invalid and absent updates within this process.
  private final Map<Long, VersionHistory> histories = new HashMap<>();
  private volatile State state = new State(false, Error.NONE, Map.of());

  public TenantApprovalRouteRegistry(@Value("${" + FILE_PROPERTY + ":}") String file) {
    if (file != null && !file.isBlank()) {
      LoadResult result;
      try {
        result = file.length() > MAX_PATH ? fail(Error.LOAD_FAILED) : replaceFromFile(Path.of(file));
      } catch (RuntimeException failure) {
        result = fail(Error.LOAD_FAILED);
      }
      if (result.error() != Error.NONE) LOG.warn("Legacy approval routes: {}", result.error());
      result.invalidTenants().forEach((id, error) ->
          LOG.warn("Legacy approval routes: tenantId={} code={}", id, error));
    }
  }

  /** Caller retains ownership of the stream. Each call replaces the entire configuration. */
  public synchronized LoadResult replace(InputStream input) {
    TenantApprovalRouteConfigLoader.Parsed parsed = loader.read(input);
    if (parsed.error() != Error.NONE) return fail(parsed.error());
    long newTenants = parsed.tenants().entrySet().stream()
        .filter(e -> e.getValue().error() == Error.NONE && !histories.containsKey(e.getKey())).count();
    if (newTenants > TenantApprovalRouteConfigLoader.MAX_TENANTS - histories.size())
      return fail(Error.TENANT_LIMIT);

    Map<Long, TenantApprovalRouteConfigLoader.Entry> published = new LinkedHashMap<>();
    Map<Long, Error> invalid = new LinkedHashMap<>();
    parsed.tenants().forEach((id, entry) -> {
      Error error = entry.error();
      if (error == Error.NONE) {
        VersionHistory history = histories.computeIfAbsent(id, ignored -> new VersionHistory());
        error = history.accept(entry.tenant());
      }
      if (error != Error.NONE) {
        published.put(id, TenantApprovalRouteConfigLoader.Entry.invalid(error));
        invalid.put(id, error);
      } else {
        published.put(id, entry);
      }
    });
    state = new State(parsed.enabled(), Error.NONE, Map.copyOf(published));
    return new LoadResult(Error.NONE, invalid);
  }

  /** Local absolute file only; an unreadable update closes all routes. */
  public synchronized LoadResult replaceFromFile(Path path) {
    try {
      if (path == null || !path.isAbsolute() || path.toString().length() > MAX_PATH
          || path.toString().startsWith("\\\\") || !Files.isRegularFile(path))
        return fail(Error.LOAD_FAILED);
      try (InputStream input = Files.newInputStream(path)) {
        return replace(input);
      }
    } catch (IOException | RuntimeException failure) {
      return fail(Error.LOAD_FAILED);
    }
  }

  /** Explicit positive tenant only; each result is from one atomically captured state. */
  public UnauthorisedApprovalRoute.Snapshot current(long tenantId) {
    if (tenantId <= 0) throw new IllegalArgumentException("tenantId must be positive");
    State captured = state;
    if (captured.error() != Error.NONE)
      return snapshot(tenantId, null, false, false, Status.ROUTE_INVALID, captured.error(), null);
    TenantApprovalRouteConfigLoader.Entry entry = captured.tenants().get(tenantId);
    if (entry == null)
      return snapshot(tenantId, null, captured.enabled(), false,
          captured.enabled() ? Status.NO_ROUTE : Status.DISABLED, Error.NONE, null);
    if (entry.error() != Error.NONE)
      return snapshot(tenantId, null, captured.enabled(), false, Status.ROUTE_INVALID, entry.error(), null);
    TenantApprovalRouteConfigLoader.Tenant tenant = entry.tenant();
    Status status = !captured.enabled() || !tenant.enabled() ? Status.DISABLED
        : tenant.bindings().isEmpty() ? Status.NO_ROUTE : Status.CANDIDATES;
    return snapshot(tenantId, tenant.revision(), captured.enabled(), tenant.enabled(), status,
        Error.NONE, tenant);
  }

  private static UnauthorisedApprovalRoute.Snapshot snapshot(long id, String revision,
      boolean global, boolean tenantEnabled, Status status, Error error,
      TenantApprovalRouteConfigLoader.Tenant tenant) {
    return new UnauthorisedApprovalRoute.Snapshot(id, revision,
        tenant == null ? null : tenant.contentVersion(), global, tenantEnabled, status, error,
        tenant == null || status != Status.CANDIDATES ? java.util.List.of() : tenant.bindings());
  }

  private synchronized LoadResult fail(Error error) {
    state = new State(false, error, Map.of());
    return new LoadResult(error, Map.of());
  }

  public record LoadResult(Error error, Map<Long, Error> invalidTenants) {
    public LoadResult { invalidTenants = Map.copyOf(invalidTenants); }
  }

  private record State(boolean enabled, Error error,
      Map<Long, TenantApprovalRouteConfigLoader.Entry> tenants) {}

  private static final class VersionHistory {
    private final Map<String, TenantApprovalRouteConfigLoader.Tenant> seen = new HashMap<>();
    private String last;

    Error accept(TenantApprovalRouteConfigLoader.Tenant candidate) {
      String revision = candidate.revision();
      if (revision.equals(last))
        return candidate.equals(seen.get(revision)) ? Error.NONE : Error.REVISION_REUSED;
      if (seen.containsKey(revision)) return Error.REVISION_REUSED;
      if (seen.size() >= MAX_REVISIONS) return Error.REVISION_LIMIT;
      seen.put(revision, candidate);
      last = revision;
      return Error.NONE;
    }
  }
}
