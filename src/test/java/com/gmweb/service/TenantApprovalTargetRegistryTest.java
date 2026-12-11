package com.gmweb.service;

import static com.gmweb.service.TenantApprovalTargetConfigTest.*;
import static com.gmweb.service.UnverifiedApprovalTarget.Error;
import static com.gmweb.service.UnverifiedApprovalTarget.Status;
import static org.junit.jupiter.api.Assertions.*;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class TenantApprovalTargetRegistryTest {
  @Test void malformedUnicodeReplacementClosesCandidatesAndPreservesCapture() {
    String base = one("v1");
    String high = base.replace("'secret-a'", "\"" + "\\uD800" + "\"");
    String otherHigh = base.replace("'secret-a'", "\"" + "\\uD801" + "\"");
    var registry = new TenantApprovalTargetRegistry("");
    var captured = registry.replace(stream(base)).tenant(42).tenant();
    assertNotNull(captured);
    for (String malformed : new String[] {high, otherHigh,
        base.replace("'secret-a'", "\"" + "\\uDC00" + "\""),
        base.replace("'secret-a'", "\"prefix" + "\\uD800" + "suffix\"")}) {
      var replacement = registry.replace(stream(malformed)).tenant(42);
      assertEquals(Status.INVALID, replacement.status());
      assertNull(replacement.tenant());
      assertNull(registry.capture().tenant(42).tenant());
    }
    assertEquals("secret-a", captured.target("target-a").secretRef());
    assertEquals("v1", captured.revision());
    assertEquals(Status.CANDIDATES, registry.replace(stream(one("v2"))).tenant(42).status());
    assertEquals(Error.REVISION_REUSED, registry.replace(stream(one("v2").replace("secret-a", "secret-b")))
        .tenant(42).error());
    assertEquals(Status.CANDIDATES, registry.replace(stream(one("v3"))).tenant(42).status());

    // The V01 pair must never be published, including when there was no prior valid snapshot.
    var fromEmpty = new TenantApprovalTargetRegistry("");
    for (String malformed : new String[] {high, otherHigh}) {
      var result = fromEmpty.replace(stream(malformed)).tenant(42);
      assertEquals(Status.INVALID, result.status());
      assertNull(result.tenant());
    }
  }

  @Test void versionsClearInvalidUpdatesAndPreserveImmutableCaptures() {
    var registry = new TenantApprovalTargetRegistry("");
    var v1 = registry.replace(stream(one("v1")));
    var captured = v1.tenant(42).tenant();
    assertEquals(Status.CANDIDATES, v1.tenant(42).status());
    assertEquals(captured.fingerprint(), registry.replace(stream(one("v1"))).tenant(42).tenant().fingerprint());
    assertThrows(UnsupportedOperationException.class, () -> v1.tenants().clear());
    assertEquals(1, captured.targetCount());
    var changedWithoutRevision = registry.replace(stream(one("v1").replace("secretVersion: 's1'", "secretVersion: 's2'")));
    assertEquals(Error.REVISION_REUSED, changedWithoutRevision.tenant(42).error());
    assertNull(changedWithoutRevision.tenant(42).tenant());
    var v2 = registry.replace(stream(one("v2")));
    assertEquals(Status.CANDIDATES, v2.tenant(42).status());
    assertEquals(Error.REVISION_REUSED, registry.replace(stream(one("v1"))).tenant(42).error());
    assertEquals("v1", captured.revision());
    assertEquals("s1", captured.target("target-a").secretVersion());
    assertEquals("v2", v2.tenant(42).tenant().revision());
  }

  @Test void unreadableAndMalformedReplacementNeverReturnOldCandidate() {
    var registry = new TenantApprovalTargetRegistry("");
    registry.replace(stream(one("v1")));
    InputStream broken = new InputStream() {
      @Override public int read() throws IOException { throw new IOException("sensitive-marker"); }
    };
    var unavailable = registry.replace(broken);
    assertEquals(Status.UNAVAILABLE, unavailable.tenant(42).status());
    assertEquals(Error.LOAD_FAILED, unavailable.tenant(42).error());
    assertNull(unavailable.tenant(42).tenant());
    assertEquals(Error.REVISION_REUSED, registry.replace(stream(one("v1"))).tenant(42).error());
    registry.replace(stream(one("v2")));
    InputStream unchecked = new InputStream() {
      @Override public int read() { throw new IllegalStateException("sensitive-marker"); }
    };
    assertEquals(Error.LOAD_FAILED, registry.replace(unchecked).error());
    registry.replace(stream(one("v3")));
    assertEquals(Error.INPUT_INVALID, registry.replace(stream("schemaVersion: [" )).error());
    assertEquals(Status.INVALID, registry.capture().tenant(42).status());
    assertNull(registry.capture().tenant(42).tenant());
    assertFalse(unavailable.toString().contains("sensitive-marker"));
  }

  @Test void invalidTenantIsIsolatedAndItsEarlierRevisionCannotBeResurrected() {
    var registry = new TenantApprovalTargetRegistry("");
    String two = one("v1") + tenant(43, true, "v1", target(43, 8, "other", "other.example.invalid", "PRIVATE_IM"));
    assertEquals(Status.CANDIDATES, registry.replace(stream(two)).tenant(43).status());
    String invalidA = two.replaceFirst("authMode: BEARER", "authMode: HMAC");
    var state = registry.replace(stream(invalidA));
    assertEquals(Status.INVALID, state.tenant(42).status());
    assertEquals(Status.CANDIDATES, state.tenant(43).status());
    state = registry.replace(stream(two));
    assertEquals(Error.REVISION_REUSED, state.tenant(42).error());
    assertEquals(Status.CANDIDATES, state.tenant(43).status());
  }

  @Test void historyCapacityFailsClosedWithoutEviction() {
    var registry = new TenantApprovalTargetRegistry("");
    for (int i = 0; i < TenantApprovalTargetRegistry.MAX_REVISIONS; i++)
      assertEquals(Status.CANDIDATES, registry.replace(stream(one("v" + i))).tenant(42).status());
    assertEquals(Error.REVISION_LIMIT, registry.replace(stream(one("overflow"))).tenant(42).error());
    assertEquals(Error.REVISION_REUSED, registry.replace(stream(one("v0"))).tenant(42).error());
    var tenants = new TenantApprovalTargetRegistry("");
    for (int i = 1; i <= TenantApprovalTargetRegistry.MAX_HISTORY_TENANTS; i++)
      assertEquals(Status.CANDIDATES, tenants.replace(stream(document(tenant(i, true, "v1", "")))).tenant(i).status());
    assertEquals(Error.TENANT_LIMIT, tenants.replace(stream(document(tenant(65, true, "v1", "")))).error());
  }

  @Test void fingerprintChangesWithFieldsButNotInputOrdering() {
    String base = one("rev-1");
    String fingerprint = view(base, 42).tenant().fingerprint();
    for (String changed : new String[] {
        base.replace("userId: 7", "userId: 8"), base.replace("target-a", "target-b"),
        base.replace("PRIVATE_WEBHOOK", "PRIVATE_IM"), base.replace("/hook", "/different"),
        base.replace("notify.example.invalid", "other.example.invalid"), base.replace("secret-a", "secret-b"),
        base.replace("secretVersion: 's1'", "secretVersion: 's2'"), base.replace("proof-a", "proof-b"),
        base.replace("ownershipProofVersion: 'p1'", "ownershipProofVersion: 'p2'"),
        base.replace("network-a", "network-b"), base.replace("networkPolicyVersion: 'n1'", "networkPolicyVersion: 'n2'"),
        base.replace("enabled: true", "enabled: false"), base.replace("rev-1", "rev-2") }) {
      var parsed = parse(changed);
      assertEquals(Error.NONE, parsed.error());
      assertNotEquals(fingerprint, parsed.tenants().get(42L).tenant().fingerprint());
    }
    String a = target(42, 7, "a", "a.example.invalid", "PRIVATE_IM");
    String b = target(42, 7, "b", "b.example.invalid", "PRIVATE_WEBHOOK");
    String first = document(tenant(42, true, "rev-1", a + b));
    String reordered = document(tenant(42, true, "rev-1", b + a));
    assertEquals(view(first, 42).tenant().fingerprint(), view(reordered, 42).tenant().fingerprint());
    String swappedFields = base.replace("        authMode: BEARER\n        authProtocol: BEARER_V1\n",
        "        authProtocol: BEARER_V1\n        authMode: BEARER\n");
    assertEquals(fingerprint, view(swappedFields, 42).tenant().fingerprint());
  }

  @Test void filePropertyIsOptionalAndIoFailureHasDistinctOrigin(@TempDir Path directory) throws IOException {
    Path path = directory.resolve("target.yml");
    Files.writeString(path, one("v1"));
    new ApplicationContextRunner().withBean(TenantApprovalTargetRegistry.class).run(context ->
        assertEquals(Error.NOT_CONFIGURED, context.getBean(TenantApprovalTargetRegistry.class).capture().error()));
    new ApplicationContextRunner().withBean(TenantApprovalTargetRegistry.class)
        .withPropertyValues("app.legacy-approval-events.target-file=" + path).run(context -> {
          var registry = context.getBean(TenantApprovalTargetRegistry.class);
          assertEquals(Status.CANDIDATES, registry.capture().tenant(42).status());
          assertEquals(Status.UNAVAILABLE, registry.replaceFromFile(directory.resolve("absent.yml")).tenant(42).status());
          assertEquals(Error.LOAD_FAILED, registry.capture().error());
        });
    Files.writeString(path, "schemaVersion: [");
    assertEquals(Error.INPUT_INVALID, new TenantApprovalTargetRegistry(path.toString()).capture().error());
  }

  @Test void readersSeeOneCompleteStateWhileReplacementIsInProgress() throws Exception {
    var registry = new TenantApprovalTargetRegistry("");
    String oldDoc = one("v1") + tenant(43, true, "v1", target(43, 8, "b", "other.example.invalid", "PRIVATE_IM"));
    String newDoc = one("v2") + tenant(43, true, "v2", target(43, 8, "b", "other.example.invalid", "PRIVATE_IM"));
    var oldState = registry.replace(stream(oldDoc));
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    InputStream gated = new FilterInputStream(stream(newDoc)) {
      boolean first = true;
      @Override public int read(byte[] b, int off, int len) throws IOException {
        if (first) {
          first = false; entered.countDown();
          try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("timeout"); }
          catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(); }
        }
        return super.read(b, off, len);
      }
    };
    var executor = Executors.newSingleThreadExecutor();
    try {
      var future = executor.submit(() -> registry.replace(gated));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      var during = registry.capture();
      assertSame(oldState, during);
      assertEquals("v1", during.tenant(42).tenant().revision());
      assertEquals("v1", during.tenant(43).tenant().revision());
      release.countDown();
      var after = future.get(5, TimeUnit.SECONDS);
      assertSame(after, registry.capture());
      assertEquals("v2", after.tenant(42).tenant().revision());
      assertEquals("v2", after.tenant(43).tenant().revision());
      assertEquals("v1", oldState.tenant(42).tenant().revision());
      assertEquals("v1", oldState.tenant(43).tenant().revision());
    } finally {
      release.countDown();
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }
}
