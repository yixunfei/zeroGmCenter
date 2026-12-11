package com.gmweb.approvaltarget.owner;

import static org.junit.jupiter.api.Assertions.*;

import com.gmweb.approvaltarget.config.ApprovalConfigDecoder;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigBinding;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Boot;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Durable;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Issued;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Candidate;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.FrozenLease;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.FenceResult;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.ConfigPayload;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.Challenge;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.Mark;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.springframework.test.util.ReflectionTestUtils;

/** Test-only bridge from the simulated authority/MySQL backend to the real CONFIG gate. */
public final class ConfigSimulationT1Fixture implements AutoCloseable {
  private final ConfigSimulationJdbc.Settings settings = ConfigSimulationJdbc.Settings.fromEnvironment();
  private final ConfigSimulationJdbc db = new ConfigSimulationJdbc(settings);
  private final ApprovalConfigRecoveryAuthority authority;
  private final Boot boot;
  private Boot recovery;
  private Boot uninstalled;
  private Issued faulted;
  private Issued original, uninstalledLease;
  private Challenge renewal;
  private Candidate candidate;
  private List<FrozenLease> frozen;
  private Durable expected;
  private static final String CHANGE = "simulation-fence-change-1";

  public record Published(String source, String scope, String epoch, long generation, String digest,
      long durableVersion, ConfigBinding binding) {}

  public ConfigSimulationT1Fixture() {
    db.createEmpty();
    var createdAuthority = new ApprovalConfigRecoveryAuthority(db);
    try {
      authority = createdAuthority;
      boot = authority.start();
      expected = db.readFresh();
      assertEquals(ConfigSimulationJdbc.empty(), expected);
    } catch (Throwable failure) {
      try { createdAuthority.close(); }
      finally { db.close(); }
      throw failure;
    }
  }

  public Published publish(boolean enabled) {
    return publish(enabled, 60);
  }

  public Published publish(boolean enabled, int leaseSeconds) {
    assertEquals(ConfigSimulationJdbc.empty(), expected, "one bootstrap per namespace");
    byte[] bytes = payload(enabled);
    var issue = authority.issue(boot, boot.begin(), leaseSeconds, bytes);
    original = issue;
    authority.publish(boot, issue);
    assertEquals(1, boot.adapter.authCalls);
    assertEquals(1, boot.adapter.casCalls);
    assertEquals(1, boot.adapter.commits);
    assertEquals(1, db.updates.get());
    expected = new Durable(new Mark("source", "epoch", 1, "d1", Map.of(42L, "scope-42")),
        ConfigPayload.boundedCopy(bytes), Map.of(42L, 1L, 99L, 7L), "history-1", 1);
    assertEquals(ApprovalConfigRecoveryAuthority.mark(issue.root), expected.mark());
    assertArrayEquals(issue.root.configPayload().bytesCopy(), expected.bytes().bytesCopy());
    assertDurableUnchanged();
    return published(enabled);
  }

  /** A second model instance receives a lease but never authenticates or installs a root. */
  public void issueUninstalledB() {
    assertNotNull(original);
    assertNull(uninstalled);
    uninstalled = authority.start("instance-b");
    uninstalledLease = authority.issueCurrent(uninstalled, uninstalled.begin(), 80);
    assertNotEquals(boot.instanceId, uninstalled.instanceId);
    assertEquals(uninstalled.instanceId, uninstalledLease.cycle.instanceId());
    assertEquals(uninstalled.instanceId, uninstalledLease.root.lease().instanceId());
    assertEquals(uninstalled.name, uninstalledLease.cycle.bootNonce());
    assertEquals(uninstalled.name, uninstalledLease.root.lease().bootNonce());
    assertEquals(0, uninstalled.adapter.authCalls);
    assertEquals(0, uninstalled.adapter.casCalls);
    assertEquals(2, authority.issuedCount());
    assertDurableUnchanged();
  }

  /** Construct D2 and the renewal challenge before entering the issuance barrier. */
  public void prepareFenceChange() {
    assertNotNull(uninstalledLease);
    renewal = boot.begin();
    byte[] bytes = payload(true, "s2", "simulation-enabled-r2");
    Durable next = new Durable(new Mark("source", "epoch", 2, "d2", Map.of(42L, "scope-42")),
        ConfigPayload.boundedCopy(bytes), Map.of(42L, 2L, 99L, 7L),
        "history-1|d1->d2:simulation-enabled-r2", 2);
    var tenant = ApprovalConfigDecoder.decode(bytes).tenants().get(42L);
    var present = assertInstanceOf(Present.class, tenant.fact());
    assertEquals("scope-42", tenant.scopeId());
    assertEquals("simulation-enabled-r2", present.binding().revision());
    assertEquals(2, present.binding().candidates().size());
    assertEquals(java.util.Set.of("deleted"), present.binding().tombstones());
    assertNotEquals(expected.bytes(), next.bytes());
    candidate = new Candidate(next, "d1", "simulation-enabled-r2");
  }

  public void beginFenceAndRejectRenewal() {
    assertNotNull(renewal);
    frozen = authority.beginFence(CHANGE, expected.mark());
    assertEquals(2, frozen.size());
    assertFrozen(frozen.get(0), original, 120);
    assertFrozen(frozen.get(1), uninstalledLease, 80);
    // Demonstrate A is still live when the source rejects the prepared renewal.
    try (var read = assertInstanceOf(ApprovalConfigPublicationGate.ConfigRead.class, gate().open(42))) {
      assertNotNull(read.view()); read.finishRead();
    }
    assertThrows(IllegalStateException.class, () -> authority.issueCurrent(boot, renewal, 140));
    assertEquals(2, authority.issuedCount());
    assertEquals(2, frozen.size());
    assertEquals(0, db.nextCasTransactions.get());
    assertDurableUnchanged();
  }

  private void assertFrozen(FrozenLease item, Issued issue, int seconds) {
    assertSame(issue, item.issued());
    assertEquals(issue.root.lease().instanceId(), item.instanceId());
    assertEquals(issue.root.lease().bootNonce(), item.bootNonce());
    assertEquals(issue.root.lease().leaseId(), item.leaseId());
    assertEquals(ApprovalConfigRecoveryAuthority.BASE.plusSeconds(seconds), item.notAfter());
    assertEquals("trusted", item.timeBase());
    assertEquals(expected.mark(), item.oldMark());
  }

  public void fenceAAndAcknowledge() {
    authority.fenceAndAck(CHANGE, original);
    assertTrue(authority.hasFenceAck(CHANGE, original));
    assertFalse(authority.hasFenceAck(CHANGE, uninstalledLease));
    assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, gate().open(42));
    var failure = assertThrows(OwnerSnapshotException.class,
        () -> authority.publishAs(boot, renewal, original.root, original.proof));
    assertEquals("OWNER_UNAVAILABLE", failure.getMessage());
    assertEquals(2, authority.issuedCount());
    assertDurableUnchanged();
  }

  public void assertPendingAt79() {
    authority.setTime(79);
    assertTrue(ApprovalConfigRecoveryAuthority.BASE.plusSeconds(79).isBefore(original.root.lease().notAfter()));
    assertTrue(ApprovalConfigRecoveryAuthority.BASE.plusSeconds(79).isBefore(uninstalledLease.root.lease().notAfter()));
    int writes = db.updates.get(), attempts = db.nextCasTransactions.get();
    assertEquals(FenceResult.PENDING, authority.tryCommit(CHANGE, expected, candidate));
    assertEquals(0, attempts);
    assertEquals(attempts, db.nextCasTransactions.get());
    assertEquals(writes, db.updates.get());
    assertEquals(2, frozen.size());
    assertFalse(authority.hasFenceAck(CHANGE, uninstalledLease));
    assertThrows(IllegalStateException.class, () -> authority.issueCurrent(boot, renewal, 140));
    assertDurableUnchanged();
  }

  public void commitAt80() {
    authority.setTime(80);
    assertEquals(ApprovalConfigRecoveryAuthority.BASE.plusSeconds(80), uninstalledLease.root.lease().notAfter());
    assertTrue(ApprovalConfigRecoveryAuthority.BASE.plusSeconds(80).isBefore(original.root.lease().notAfter()));
    assertTrue(authority.hasFenceAck(CHANGE, original));
    assertFalse(authority.hasFenceAck(CHANGE, uninstalledLease));
    assertEquals(FenceResult.COMMITTED, authority.tryCommit(CHANGE, expected, candidate));
    assertEquals(1, db.nextCasTransactions.get());
    assertEquals(2, db.updates.get());
    long commitConnection = db.connectionId("next-cas");
    Durable actual = db.readFresh();
    assertTrue(commitConnection > 0);
    assertNotEquals(commitConnection, db.connectionId("verify"));
    assertDurable(candidate.next(), actual);
    expected = candidate.next(); // prepared before the fence; never derive the expectation from actual
    assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, gate().open(42));
    assertEquals(2, authority.issuedCount());
    System.out.println("fence simulation: 79s pending, 80s mixed ACK/expiry committed D2; removed floor 99 retained");
  }

  private static void assertDurable(Durable wanted, Durable actual) {
    assertEquals(wanted.mark().sourceId(), actual.mark().sourceId());
    assertEquals(wanted.mark().epoch(), actual.mark().epoch());
    assertEquals(wanted.mark().generation(), actual.mark().generation());
    assertEquals(wanted.mark().digest(), actual.mark().digest());
    assertEquals(wanted.mark().scopes(), actual.mark().scopes());
    assertArrayEquals(wanted.bytes().bytesCopy(), actual.bytes().bytesCopy());
    assertEquals(wanted.floors(), actual.floors());
    assertEquals(wanted.history(), actual.history());
    assertEquals(wanted.version(), actual.version());
  }

  /** Commit D, then fail the simulated response before the Store can install its root. */
  public Published failAfterCommittedCas() {
    assertEquals(ConfigSimulationJdbc.empty(), expected, "one bootstrap per namespace");
    byte[] bytes = payload(true);
    faulted = authority.issue(boot, boot.begin(), 60, bytes);
    boot.adapter.throwAfterCas = true;
    var failure = assertThrows(OwnerSnapshotException.class, () -> authority.publish(boot, faulted));
    assertEquals("OWNER_UNAVAILABLE", failure.getMessage());
    assertEquals(1, boot.adapter.authCalls);
    assertEquals(1, boot.adapter.casCalls);
    assertEquals(1, boot.adapter.commits);
    assertEquals(1, db.casTransactions.get());
    assertEquals(1, db.updates.get());
    assertEquals(0, db.rollbacks.get());
    long casConnection = db.connectionId("cas");
    expected = db.readFresh();
    assertTrue(casConnection > 0);
    assertNotEquals(casConnection, db.connectionId("verify"), "committed D must be read independently");
    assertEquals(ApprovalConfigRecoveryAuthority.mark(faulted.root), expected.mark());
    assertArrayEquals(bytes, expected.bytes().bytesCopy());
    assertArrayEquals(faulted.root.configPayload().bytesCopy(), expected.bytes().bytesCopy());
    assertEquals(1, expected.version());
    assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, gate().open(42));
    return published(true);
  }

  /** Simulated retirement and acknowledgement, not an operating-system process restart. */
  public void retireAndStartRecovery() {
    assertNotNull(faulted);
    assertNull(recovery);
    authority.retire(boot);
    authority.ackAll(boot);
    assertTrue(authority.ended(faulted), "the old issued lease must be terminal");
    assertEquals("RETIRED", String.valueOf(ReflectionTestUtils.getField(boot, "status")));
    assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(boot.store, "closed"));
    assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, gate().open(42));
    recovery = authority.start();
    // The model uses deterministic per-boot nonce counters; ensure a fresh test nonce across boots.
    recovery.nonceSequence.set(boot.nonceSequence.get());
    assertNotEquals(boot.name, recovery.name);
    assertEquals("STARTING", String.valueOf(ReflectionTestUtils.getField(recovery, "status")));
  }

  public void recoverCurrent() {
    assertRecoveryWindow();
    Issued issue = authority.issueCurrent(recovery, recovery.begin(), 100);
    assertNewChallenge(issue);
    assertEquals(expected.mark(), ApprovalConfigRecoveryAuthority.mark(issue.root));
    assertEquals(expected.bytes(), issue.root.configPayload());
    authority.publish(recovery, issue);
    assertEquals(1, recovery.adapter.authCalls);
    assertEquals(1, recovery.adapter.casCalls);
    assertEquals(1, recovery.adapter.commits);
    assertEquals(2, db.casTransactions.get());
    assertEquals(1, db.updates.get(), "equal-state recovery must not write new semantics");
    assertEquals(0, db.rollbacks.get());
    assertDurableUnchanged();
  }

  public void rejectChangedRecovery() {
    assertRecoveryWindow();
    Issued issue = authority.issue(recovery, recovery.begin(), 100, payload(true, "s2"));
    assertNewChallenge(issue);
    assertEquals(expected.mark(), ApprovalConfigRecoveryAuthority.mark(issue.root));
    assertNotEquals(expected.bytes(), issue.root.configPayload());
    var changed = assertInstanceOf(Present.class,
        ApprovalConfigDecoder.decode(issue.root.configPayload().bytesCopy()).tenants().get(42L).fact());
    assertTrue(changed.binding().enabled());
    assertNotEquals(published(true).binding(), changed.binding());
    assertDoesNotThrow(() -> ApprovalOwnerConfigValidation.check(issue.root, issue.proof, null));
    int beforeCas = db.casTransactions.get();
    var failure = assertThrows(OwnerSnapshotException.class, () -> authority.publish(recovery, issue));
    assertEquals("OWNER_UNAVAILABLE", failure.getMessage());
    assertEquals(1, recovery.adapter.authCalls, "valid candidate reached simulated authentication");
    assertEquals(0, recovery.adapter.casCalls, "different full bytes must be rejected before CAS");
    assertEquals(beforeCas, db.casTransactions.get());
    assertEquals(1, db.updates.get());
    assertEquals(0, db.rollbacks.get());
    assertDurableUnchanged();
    assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, recoveryGate().open(42));
  }

  private void assertRecoveryWindow() {
    assertNotNull(recovery);
    assertTrue(authority.ended(faulted));
    assertEquals("RETIRED", String.valueOf(ReflectionTestUtils.getField(boot, "status")));
    assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(boot.store, "closed"));
    assertEquals("STARTING", String.valueOf(ReflectionTestUtils.getField(recovery, "status")));
    assertDurableUnchanged();
  }

  private void assertNewChallenge(Issued issue) {
    assertNotSame(faulted.cycle, issue.cycle);
    assertNotEquals(faulted.cycle.nonce(), issue.cycle.nonce());
    assertNotEquals(faulted.cycle.bootNonce(), issue.cycle.bootNonce());
    assertEquals(recovery.name, issue.cycle.bootNonce());
    assertFalse(authority.ended(issue));
  }

  private Published published(boolean enabled) {
    var tenant = ApprovalConfigDecoder.decode(expected.bytes().bytesCopy()).tenants().get(42L);
    var present = assertInstanceOf(Present.class, tenant.fact());
    assertEquals(enabled, present.binding().enabled());
    var mark = expected.mark();
    return new Published(mark.sourceId(), tenant.scopeId(), mark.epoch(), mark.generation(), mark.digest(),
        expected.version(), present.binding());
  }

  public ApprovalConfigPublicationGate gate() { return gateFor(boot); }

  public ApprovalConfigPublicationGate recoveryGate() {
    return gateFor(java.util.Objects.requireNonNull(recovery));
  }

  private ApprovalConfigPublicationGate gateFor(Boot selected) {
    return new ApprovalConfigPublicationGate(List.of(new ApprovalConfigPublicationGate.Registration(
        selected.store, 42, "scope-42", "source", "epoch", selected.instanceId, selected.name)));
  }

  public void fence() { authority.fence(boot); }

  /** Inspection only: confirms close even after fencing makes quota recapture impossible. */
  public int activeReads() {
    return (Integer) ReflectionTestUtils.getField(boot.store, "activeReads");
  }

  public int activeRecoveryReads() {
    return (Integer) ReflectionTestUtils.getField(java.util.Objects.requireNonNull(recovery).store, "activeReads");
  }

  public void assertDurableUnchanged() {
    Durable actual = db.readFresh();
    if (expected.mark() == null) assertEquals(expected, actual);
    else assertDurable(expected, actual);
  }

  @Override public void close() {
    String namespace = (String) ReflectionTestUtils.getField(db, "namespace");
    try {
      assertEquals(0, activeReads(), "original CONFIG reads must be closed before Store shutdown");
      if (recovery != null) assertEquals(0, activeRecoveryReads(), "recovery CONFIG reads must be closed");
      if (uninstalled != null)
        assertEquals(0, ReflectionTestUtils.getField(uninstalled.store, "activeReads"), "B must have no active reads");
      assertDurableUnchanged();
    } finally {
      try {
        authority.close();
        assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(boot.store, "closed"));
        if (recovery != null) assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(recovery.store, "closed"));
        if (uninstalled != null) assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(uninstalled.store, "closed"));
      } finally {
        try { db.close(); }
        finally { assertEquals(db.opened.get(), db.closed.get(), "owned JDBC connections must close"); }
      }
    }
    assertNamespaceAbsent(namespace);
  }

  private void assertNamespaceAbsent(String namespace) {
    Connection connection = null;
    try {
      connection = settings.connect();
      try (Connection owned = connection;
           var statement = owned.prepareStatement("SELECT COUNT(*) FROM config_state WHERE namespace=?")) {
        statement.setString(1, namespace);
        try (var rows = statement.executeQuery()) {
          assertTrue(rows.next());
          assertEquals(0, rows.getInt(1), "only this scenario's row must be removed");
        }
      }
      assertTrue(connection.isClosed(), "verification connection must close");
    } catch (SQLException ex) {
      throw new IllegalStateException("CONFIG simulation cleanup verification failed", ex);
    }
  }

  private static byte[] payload(boolean enabled) { return payload(enabled, "s1"); }

  private static byte[] payload(boolean enabled, String secretVersion) {
    return payload(enabled, secretVersion, "simulation-" + (enabled ? "enabled" : "disabled") + "-d01");
  }

  private static byte[] payload(boolean enabled, String secretVersion, String revision) {
    String yaml = "schemaVersion: 1\ntenants:\n  '42':\n    enabled: " + enabled
        + "\n    revision: '" + revision + "'\n"
        + (enabled ? "    targets:\n" + target(7, secretVersion) + target(8, secretVersion) : "    targets: {}\n");
    try {
      var bytes = new ByteArrayOutputStream();
      var out = new DataOutputStream(bytes);
      out.writeBytes("GMC1"); out.writeInt(1); out.writeLong(42); write(out, "scope-42");
      out.writeByte(1); out.writeByte(1); out.writeInt(enabled ? 1 : 0);
      if (enabled) write(out, "deleted");
      write(out, yaml); out.flush(); return bytes.toByteArray();
    } catch (IOException impossible) { throw new AssertionError(impossible); }
  }

  private static String target(int user, String secretVersion) {
    String suffix = "42-" + user, host = "host" + suffix + ".example.invalid";
    return "      'target-" + suffix + "':\n        tenantId: 42\n        userId: " + user
        + "\n        targetRef: 'target-" + suffix + "'\n        channel: PRIVATE_WEBHOOK\n"
        + "        endpoint: 'https://" + host + "/hook?x=1'\n        allowedHost: '" + host + "'\n"
        + "        secretRef: 'secret-" + suffix + "'\n        secretVersion: '" + secretVersion + "'\n"
        + "        authMode: BEARER\n        authProtocol: BEARER_V1\n"
        + "        ownershipProofRef: 'proof-" + suffix + "'\n        ownershipProofVersion: 'p1'\n"
        + "        networkPolicyRef: 'network-" + suffix + "'\n        networkPolicyVersion: 'n1'\n";
  }

  private static void write(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length); out.write(bytes);
  }
}
