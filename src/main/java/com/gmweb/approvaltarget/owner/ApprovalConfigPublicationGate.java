package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.Absent;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigBinding;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Invalid;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.InvalidCode;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.PartialCandidate;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStore.Read;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStore.ReadMetadata;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Local CONFIG gate; the public default has no registered, usable source. */
public final class ApprovalConfigPublicationGate {
  private static final Unavailable UNAVAILABLE = new Unavailable();
  private final Map<Long, Registration> registrations;

  public ApprovalConfigPublicationGate() { this(List.of()); }

  /** Only trusted owner-package assembly may register a Store and its complete identity. */
  ApprovalConfigPublicationGate(List<Registration> registrations) {
    try {
      if (registrations == null || registrations.size() > 64) throw OwnerInput.invalid();
      Map<Long, Registration> snapshot = new HashMap<>();
      for (Registration registration : registrations) {
        if (registration == null || snapshot.size() >= 64
            || snapshot.putIfAbsent(registration.tenantId(), registration) != null) throw OwnerInput.invalid();
      }
      this.registrations = Map.copyOf(snapshot);
    } catch (RuntimeException ignored) {
      throw OwnerInput.invalid();
    }
  }

  record Registration(ApprovalOwnerSnapshotStore store, long tenantId, String scopeId,
      String sourceId, String epoch, String instanceId, String bootNonce) {
    Registration {
      OwnerInput.required(store); OwnerInput.positive(tenantId); OwnerInput.text(scopeId, 512);
      OwnerInput.version(sourceId); OwnerInput.version(epoch);
      OwnerInput.text(instanceId, 512); OwnerInput.text(bootNonce, 512);
    }
    @Override public String toString() { return "Registration"; }
  }

  /** A returned ConfigRead owns one captured read and must be closed by the caller. */
  public OpenResult open(long eventTenantId) {
    Read read = null;
    try {
      if (eventTenantId <= 0) return UNAVAILABLE;
      Registration registration = registrations.get(eventTenantId);
      if (registration == null) return UNAVAILABLE;
      read = registration.store().capture(Kind.CONFIG, eventTenantId, registration.scopeId(),
          registration.sourceId(), registration.epoch(), registration.instanceId(), registration.bootNonce());
      ConfigRead result = new ConfigRead(read, eventTenantId, registration.scopeId(),
          registration.sourceId(), registration.epoch());
      read = null; // ownership transferred only after wrapping succeeds
      return result;
    } catch (Throwable ignored) {
      return UNAVAILABLE;
    } finally {
      if (read != null) {
        try { read.close(); } catch (Throwable ignored) { /* open still fails closed */ }
      }
    }
  }

  public sealed interface OpenResult permits ConfigRead, Unavailable {}

  public static final class Unavailable implements OpenResult {
    private Unavailable() {}
    public String code() { return "CONFIG_UNAVAILABLE"; }
    @Override public String toString() { return "Unavailable"; }
  }

  public static final class ConfigRead implements OpenResult, AutoCloseable {
    private final Read read;
    private final long tenantId;
    private final String scopeId, sourceId, epoch;
    private Phase phase = Phase.COPYING;
    private boolean viewed, closeFailed;

    private ConfigRead(Read read, long tenantId, String scopeId, String sourceId, String epoch) {
      this.read = read; this.tenantId = tenantId; this.scopeId = scopeId;
      this.sourceId = sourceId; this.epoch = epoch;
    }

    /** Returned pure values remain staged until finish and close both succeed. */
    public synchronized ConfigView view() {
      if (phase != Phase.COPYING || viewed) throw fail();
      phase = Phase.FAILED;
      try {
        var copy = read.configValues();
        if (copy == null) throw new ConfigReadException();
        ReadMetadata metadata = copy.metadata();
        if (metadata == null || metadata.kind() != Kind.CONFIG || metadata.tenantId() != tenantId
            || !scopeId.equals(metadata.scopeId()) || !sourceId.equals(metadata.sourceId())
            || !epoch.equals(metadata.epoch())) throw new ConfigReadException();
        var source = new ConfigSource(metadata.kind(), metadata.tenantId(), metadata.scopeId(),
            metadata.sourceId(), metadata.epoch(), metadata.semanticGeneration(), metadata.digest());
        var fact = copy.fact();
        ConfigView result;
        if (fact instanceof Present present && present.binding() != null
            && present.binding().tenantId() == tenantId) {
          result = new PresentView(source, present.binding());
        } else if (fact instanceof Absent) {
          result = new NotConfiguredView(source);
        } else if (fact instanceof Invalid invalid && invalid.code() != null && invalid.partials() != null) {
          Map<String, PartialCandidate> partials = Map.copyOf(invalid.partials());
          for (PartialCandidate partial : partials.values()) {
            if (partial.tenantId() != tenantId) throw new ConfigReadException();
          }
          result = new InvalidView(source, invalid.code(), partials);
        } else {
          throw new ConfigReadException();
        }
        viewed = true;
        phase = Phase.COPYING;
        return result;
      } catch (Throwable ignored) {
        throw new ConfigReadException();
      }
    }

    public synchronized void finishRead() {
      if (phase == Phase.FINISHED) return;
      if (phase != Phase.COPYING || !viewed) throw fail();
      phase = Phase.FAILED; // no retry if the underlying barrier or time check fails
      try {
        read.finishRead();
        phase = Phase.FINISHED;
      } catch (Throwable ignored) {
        throw new ConfigReadException();
      }
    }

    @Override public synchronized void close() {
      if (phase == Phase.CLOSED) {
        if (closeFailed) throw new ConfigReadException();
        return;
      }
      phase = Phase.CLOSED; // one release attempt even when the underlying close fails
      try {
        read.close();
      } catch (Throwable ignored) {
        closeFailed = true;
        throw new ConfigReadException();
      }
    }

    private ConfigReadException fail() {
      if (phase != Phase.CLOSED) phase = Phase.FAILED;
      return new ConfigReadException();
    }
    @Override public String toString() { return "ConfigRead"; }
  }

  private enum Phase {
    COPYING, FINISHED, FAILED, CLOSED;
    @Override public String toString() { return "ConfigReadPhase"; }
  }

  public sealed interface ConfigView permits PresentView, NotConfiguredView, InvalidView {
    ConfigSource source();
  }

  public static final class PresentView implements ConfigView {
    private final ConfigSource source;
    private final ConfigBinding binding;
    private PresentView(ConfigSource source, ConfigBinding binding) { this.source = source; this.binding = binding; }
    @Override public ConfigSource source() { return source; }
    public ConfigBinding binding() { return binding; }
    @Override public String toString() { return "PresentView"; }
  }

  public static final class NotConfiguredView implements ConfigView {
    private final ConfigSource source;
    private NotConfiguredView(ConfigSource source) { this.source = source; }
    @Override public ConfigSource source() { return source; }
    @Override public String toString() { return "NotConfiguredView"; }
  }

  public static final class InvalidView implements ConfigView {
    private final ConfigSource source;
    private final InvalidCode code;
    private final Map<String, PartialCandidate> partials;
    private InvalidView(ConfigSource source, InvalidCode code, Map<String, PartialCandidate> partials) {
      this.source = source; this.code = code; this.partials = partials;
    }
    @Override public ConfigSource source() { return source; }
    public InvalidCode code() { return code; }
    public Map<String, PartialCandidate> partials() { return partials; }
    @Override public String toString() { return "InvalidView"; }
  }

  /** A structural source value, never an authentication credential. */
  public record ConfigSource(Kind kind, long tenantId, String scopeId, String sourceId,
      String epoch, long semanticGeneration, String digest) {
    public ConfigSource {
      if (kind != Kind.CONFIG) throw OwnerInput.invalid();
      OwnerInput.positive(tenantId); OwnerInput.text(scopeId, 512); OwnerInput.version(sourceId);
      OwnerInput.version(epoch); OwnerInput.positive(semanticGeneration); OwnerInput.version(digest);
    }
    @Override public String toString() { return "ConfigSource"; }
  }

  @Override public String toString() { return "ApprovalConfigPublicationGate"; }
}
