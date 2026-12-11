package com.gmweb.service;

import static com.gmweb.service.UnverifiedApprovalTarget.Error;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Configuration state only. No part of this class is a trusted owner or delivery handle. */
@Component
final class TenantApprovalTargetRegistry {
  static final String FILE_PROPERTY = "app.legacy-approval-events.target-file";
  static final int MAX_HISTORY_TENANTS = 64, MAX_REVISIONS = 128;
  private static final int MAX_PATH = 4096;
  private final TenantApprovalTargetConfigLoader loader = new TenantApprovalTargetConfigLoader();
  // Writers are serialized; an invalid, absent or unavailable publication ends revision continuity.
  private final Map<Long, History> histories = new HashMap<>();
  private volatile UnverifiedApprovalTarget.State state = closed(Error.NOT_CONFIGURED);

  TenantApprovalTargetRegistry(@Value("${" + FILE_PROPERTY + ":}") String file) {
    if (file != null && !file.isBlank()) {
      try { replaceFromFile(file.length() > MAX_PATH ? null : Path.of(file)); }
      catch (RuntimeException failure) { fail(Error.LOAD_FAILED); }
    }
  }

  /** The caller owns the stream; never retain it or its source text. */
  synchronized UnverifiedApprovalTarget.State replace(InputStream input) {
    return publish(loader.read(input));
  }

  synchronized UnverifiedApprovalTarget.State replaceFromFile(Path path) {
    try {
      if (path == null || !path.isAbsolute() || path.toString().length() > MAX_PATH
          || path.toString().startsWith("\\\\") || !Files.isRegularFile(path)) return fail(Error.LOAD_FAILED);
      TenantApprovalTargetConfigLoader.Parsed parsed;
      try (InputStream input = Files.newInputStream(path)) { parsed = loader.read(input); }
      return publish(parsed);
    } catch (IOException | RuntimeException failure) {
      return fail(Error.LOAD_FAILED);
    }
  }

  /** Capture once and use that immutable state for every lookup in the operation. */
  UnverifiedApprovalTarget.State capture() { return state; }

  private UnverifiedApprovalTarget.State publish(TenantApprovalTargetConfigLoader.Parsed parsed) {
    if (parsed.error() != Error.NONE) return fail(parsed.error());
    long newTenants = parsed.tenants().entrySet().stream()
        .filter(e -> e.getValue().error() == Error.NONE && !histories.containsKey(e.getKey())).count();
    if (newTenants > MAX_HISTORY_TENANTS - histories.size()) return fail(Error.TENANT_LIMIT);
    histories.forEach((id, history) -> {
      var entry = parsed.tenants().get(id);
      if (entry == null || entry.error() != Error.NONE) history.last = null;
    });
    Map<Long, UnverifiedApprovalTarget.Entry> next = new LinkedHashMap<>();
    parsed.tenants().forEach((id, entry) -> {
      if (entry.error() != Error.NONE) { next.put(id, entry); return; }
      History history = histories.computeIfAbsent(id, ignored -> new History());
      Error error = history.accept(entry.tenant());
      next.put(id, error == Error.NONE ? entry : UnverifiedApprovalTarget.Entry.invalid(error));
    });
    state = new UnverifiedApprovalTarget.State(Error.NONE, next);
    return state;
  }

  private UnverifiedApprovalTarget.State fail(Error error) {
    histories.values().forEach(history -> history.last = null);
    state = closed(error);
    return state;
  }
  private static UnverifiedApprovalTarget.State closed(Error error) {
    return new UnverifiedApprovalTarget.State(error, Map.of());
  }

  private static final class History {
    private final Map<String, String> fingerprints = new HashMap<>();
    private String last;
    Error accept(UnverifiedApprovalTarget.Tenant tenant) {
      String revision = tenant.revision();
      if (revision.equals(last)) {
        if (tenant.fingerprint().equals(fingerprints.get(revision))) return Error.NONE;
        last = null;
        return Error.REVISION_REUSED;
      }
      if (fingerprints.containsKey(revision)) { last = null; return Error.REVISION_REUSED; }
      if (fingerprints.size() >= MAX_REVISIONS) { last = null; return Error.REVISION_LIMIT; }
      fingerprints.put(revision, tenant.fingerprint());
      last = revision;
      return Error.NONE;
    }
  }
}
