package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.config.ApprovalConfigDecoder;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;

/** Test-source assembly only: these adapters do not establish production trust. */
public final class ConfigLocalReadFixture implements AutoCloseable {
  private static final Instant BASE = Instant.parse("2026-11-02T00:00:00Z");
  private static final List<Kind> OWNER_KINDS = List.of(Kind.OWNERSHIP, Kind.NETWORK, Kind.SECRET);
  private final Backend config = new Backend();
  private final Backend owners = new Backend();
  private final byte[] payload;
  private final List<Long> configTenants;
  private final ApprovalOwnerSnapshotStore configStore = new ApprovalOwnerSnapshotStore(
      "instance", "boot", config, config, config.clock, config, config);
  private final ApprovalOwnerSnapshotStore ownerStore = new ApprovalOwnerSnapshotStore(
      "instance", "boot", owners, owners.clock, owners);

  public ConfigLocalReadFixture() {
    this(false);
  }

  /** Optionally omit one secret fact to exercise a trusted MISSING copy. */
  public ConfigLocalReadFixture(boolean missingSecretForUser7) {
    this(missingSecretForUser7, false);
  }

  public ConfigLocalReadFixture(boolean missingSecretForUser7, boolean matchUser8Version) {
    this(missingSecretForUser7, matchUser8Version, 43);
  }

  public ConfigLocalReadFixture(long disabledTenant) {
    this(false, true, disabledTenant);
  }

  private ConfigLocalReadFixture(boolean missingSecretForUser7, boolean matchUser8Version, long disabledTenant) {
    configTenants = List.of(42L, disabledTenant, 44L, 45L).stream().sorted().toList();
    payload = payload(disabledTenant, configTenants);
    publishConfig(10);
    publishOwners(missingSecretForUser7, matchUser8Version);
    config.clock.resetCounts();
    owners.clock.resetCounts();
  }

  public ApprovalConfigPublicationGate gate() {
    return new ApprovalConfigPublicationGate(configTenants.stream()
        .map(tenant -> new ApprovalConfigPublicationGate.Registration(configStore, tenant,
            "scope-" + tenant, "source", "epoch", "instance", "boot")).toList());
  }

  public ApprovalOwnerLocalReads bridge(boolean withNetwork) {
    var registrations = new ArrayList<ApprovalOwnerLocalReads.Registration>();
    for (Kind kind : OWNER_KINDS) {
      if (!withNetwork && kind == Kind.NETWORK) continue;
      for (long tenant : new long[] {42, 45}) registrations.add(new ApprovalOwnerLocalReads.Registration(
          ownerStore, kind, tenant, "owner-" + tenant, "source", "epoch", "instance", "boot"));
    }
    return new ApprovalOwnerLocalReads(registrations);
  }

  public void pauseConfigFinish() { config.clock.pauseFinish(); }
  public boolean awaitConfigFinish() throws InterruptedException { return config.clock.entered.await(10, TimeUnit.SECONDS); }
  public void releaseConfigFinish() { config.clock.release.countDown(); }
  public void expireConfig() { config.clock.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted"); }
  public void republishConfig() { publishConfig(60); }
  public int configFinishes() { return config.clock.finishes.get(); }
  public int ownerCaptures() { return owners.clock.captures.get(); }
  public int ownerFinishes() { return owners.clock.finishes.get(); }
  public void failThirdOwnerCaptureWithError() { owners.clock.errorCapture = 3; }
  public void clearOwnerError() { owners.clock.errorCapture = 0; }

  public void assertConfigQuotaAvailable(long tenant) {
    List<ApprovalConfigPublicationGate.ConfigRead> reads = new ArrayList<>();
    try {
      var gate = gate();
      for (int i = 0; i < 32; i++) {
        var opened = gate.open(tenant);
        if (!(opened instanceof ApprovalConfigPublicationGate.ConfigRead read)) throw new AssertionError("quota leaked");
        reads.add(read);
      }
      if (!(gate.open(tenant) instanceof ApprovalConfigPublicationGate.Unavailable)) throw new AssertionError("quota missing");
    } finally { reads.forEach(ApprovalConfigPublicationGate.ConfigRead::close); }
  }

  public void assertOwnerQuotaAvailable() {
    List<ApprovalOwnerSnapshotStore.Read> reads = new ArrayList<>();
    try {
      for (int i = 0; i < 32; i++) reads.add(ownerStore.capture(Kind.OWNERSHIP, 42,
          "owner-42", "source", "epoch", "instance", "boot"));
      try {
        ownerStore.capture(Kind.OWNERSHIP, 42, "owner-42", "source", "epoch", "instance", "boot");
        throw new AssertionError("quota missing");
      } catch (OwnerSnapshotException expected) { /* exactly 32 available */ }
    } finally { reads.forEach(ApprovalOwnerSnapshotStore.Read::close); }
  }

  private void publishConfig(int until) {
    var input = ConfigInput.boundedCopy(payload, new byte[] {7});
    Map<Long, Scope> scopes = new LinkedHashMap<>();
    ApprovalConfigDecoder.decode(payload).tenants().forEach((tenant, slot) ->
        scopes.put(tenant, new Scope(slot.scopeId(), Map.of(), slot.fact())));
    var root = new Root(Kind.CONFIG, "source", "epoch", 1, "config-digest", null,
        scopes, Map.of(), lease(until), input.payload());
    configStore.publishConfig(configStore.beginAuthentication(Kind.CONFIG), root, input.proof());
  }

  private void publishOwners(boolean missingSecretForUser7, boolean matchUser8Version) {
    Cidr cidr = new Cidr(new byte[] {10, 0, 0, 0}, 8);
    AddressTable table = new AddressTable("table-v1", new byte[] {1},
        List.of(new AddressEntry(cidr, AddressClass.PRIVATE)));
    for (Kind kind : OWNER_KINDS) {
      Map<Long, Scope> scopes = new LinkedHashMap<>();
      for (long tenant : new long[] {42, 45}) {
        Map<String, Fact> facts = new LinkedHashMap<>();
        for (int user : new int[] {7, 8}) {
          if (kind == Kind.SECRET && missingSecretForUser7 && user == 7) continue;
          String suffix = tenant + "-" + user, target = "target-" + suffix;
          String host = "host" + suffix + ".example.invalid", endpoint = "https://" + host + "/hook?x=1";
          String ref;
          Object value;
          if (kind == Kind.OWNERSHIP) {
            ref = "proof-" + suffix;
            value = new OwnershipBinding(new OwnershipRequest(tenant, user, target, Channel.PRIVATE_WEBHOOK,
                endpoint, ref, "p1"), "recipient-" + user, "identity-" + user, "scope-v1", 1,
                OwnershipState.ACTIVE);
          } else if (kind == Kind.NETWORK) {
            ref = "network-" + suffix;
            value = new NetworkBinding(new NetworkRequest(tenant, host, 443, ref, "n1"),
                List.of(cidr), "table", "table-v1", new byte[] {1}, NetworkState.APPROVED);
          } else {
            ref = "secret-" + suffix;
            value = new SecretBinding(tenant, ref, user == 8 && !matchUser8Version ? "different-version" : "s1", "acl1",
                SecretState.ACTIVE, ExactVersionCapability.IMMUTABLE_EXACT);
          }
          facts.put(ref, new Fact(ref, value));
        }
        scopes.put(tenant, new Scope("owner-" + tenant, facts));
      }
      var root = new Root(kind, "source", "epoch", 1, "owner-digest", null, scopes,
          kind == Kind.NETWORK ? Map.of("table", table) : Map.of(), lease(60));
      ownerStore.publish(ownerStore.beginAuthentication(kind), root);
    }
  }

  private static Lease lease(int until) {
    return new Lease("lease", "instance", "boot", "trusted", BASE, BASE.plusSeconds(until));
  }

  private static String target(long tenant, int user, boolean proofVersion, boolean withChannel) {
    String suffix = tenant + "-" + user, host = "host" + suffix + ".example.invalid";
    return "      'target-" + suffix + "':\n        tenantId: " + tenant + "\n"
        + "        userId: " + user + "\n        targetRef: 'target-" + suffix + "'\n"
        + (withChannel ? "        channel: PRIVATE_WEBHOOK\n" : "")
        + "        endpoint: 'https://" + host + "/hook?x=1'\n        allowedHost: '" + host + "'\n"
        + "        secretRef: 'secret-" + suffix + "'\n        secretVersion: 's1'\n"
        + "        authMode: BEARER\n        authProtocol: BEARER_V1\n"
        + "        ownershipProofRef: 'proof-" + suffix + "'\n"
        + (proofVersion ? "        ownershipProofVersion: 'p1'\n" : "")
        + "        networkPolicyRef: 'network-" + suffix + "'\n        networkPolicyVersion: 'n1'\n";
  }

  private static byte[] payload(long disabledTenant, List<Long> configTenants) {
    String yaml = "schemaVersion: 1\ntenants:\n  '42':\n    enabled: true\n    revision: 'valid'\n    targets:\n"
        + target(42, 7, true, true) + target(42, 8, true, true)
        + "  '" + disabledTenant + "':\n    enabled: false\n    revision: 'disabled'\n    targets: {}\n"
        + "  '45':\n    enabled: true\n    revision: 'invalid'\n    targets:\n"
        + target(45, 7, false, true) + target(45, 8, true, false);
    try {
      var bytes = new ByteArrayOutputStream();
      var out = new DataOutputStream(bytes);
      out.writeBytes("GMC1"); out.writeInt(configTenants.size());
      for (long tenant : configTenants) {
        out.writeLong(tenant); write(out, "scope-" + tenant); out.writeByte(1);
        out.writeByte(tenant == 44 ? 0 : 1);
        out.writeInt(tenant == 42 ? 1 : 0);
        if (tenant == 42) write(out, "deleted");
      }
      write(out, yaml); out.flush(); return bytes.toByteArray();
    } catch (IOException impossible) { throw new AssertionError(impossible); }
  }

  private static void write(DataOutputStream out, String text) throws IOException {
    byte[] value = text.getBytes(StandardCharsets.UTF_8); out.writeInt(value.length); out.write(value);
  }

  @Override public void close() { configStore.close(); ownerStore.close(); }

  private static final class Backend implements Admission, ConfigAdmission, HighWatermark, ConfigHighWatermark {
    private final Map<Kind, Mark> marks = new EnumMap<>(Kind.class);
    private ConfigMark configMark;
    final ControlledClock clock = new ControlledClock();
    public AdmissionMode authenticate(Challenge c, Root r, Root prior, Mark mark) { return AdmissionMode.BOOTSTRAP; }
    public AdmissionMode authenticate(Challenge c, Root r, ConfigProof proof, Root prior, ConfigMark mark) {
      if (proof.bytesCopy()[0] != 7) throw new IllegalStateException("private");
      return AdmissionMode.BOOTSTRAP;
    }
    public Mark load(Kind kind) { return marks.get(kind); }
    public boolean compareAndAdvance(Kind kind, Mark before, Mark after) {
      if (!Objects.equals(before, marks.get(kind))) return false;
      marks.put(kind, after); return true;
    }
    public ConfigMark loadConfig() { return configMark; }
    public boolean compareAndAdvanceConfig(ConfigMark before, ConfigMark after) {
      if (!Objects.equals(before, configMark)) return false;
      configMark = after; return true;
    }
  }

  private static final class ControlledClock implements Clock {
    volatile Bounds time = new Bounds(BASE, BASE.plusSeconds(1), 1, "trusted");
    volatile CountDownLatch entered, release;
    volatile int errorCapture;
    final AtomicInteger captures = new AtomicInteger(), finishes = new AtomicInteger();
    void resetCounts() { captures.set(0); finishes.set(0); }
    void pauseFinish() { entered = new CountDownLatch(1); release = new CountDownLatch(1); }
    public Bounds nowBounds() {
      boolean capture = false, finish = false, configFinish = false;
      for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
        if (frame.getClassName().equals(ApprovalOwnerSnapshotStore.class.getName())
            && frame.getMethodName().equals("capture")) capture = true;
        if (frame.getClassName().endsWith("ApprovalOwnerSnapshotStore$Read")
            && frame.getMethodName().equals("finishRead")) finish = true;
        if (frame.getClassName().endsWith("ApprovalConfigPublicationGate$ConfigRead")
            && frame.getMethodName().equals("finishRead")) configFinish = true;
      }
      if (capture && captures.incrementAndGet() == errorCapture) throw new AssertionError("private-owner-error");
      if (finish) finishes.incrementAndGet();
      CountDownLatch signal = entered, wait = release;
      if (configFinish && signal != null) {
        entered = null;
        signal.countDown();
        try { if (!wait.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
      }
      return time;
    }
  }
}
