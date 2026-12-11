package com.gmweb.approvaltarget.owner;

import static com.gmweb.approvaltarget.owner.ApprovalOwnerValuesTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class ApprovalOwnerDefaultsTest {
  @Test void defaultWiringIsClosedWithoutInspectingReadOrDeadline() {
    ApprovalOwnerRead read = new ApprovalOwnerRead() {
      @Override public FreshnessWitness witness() { throw new AssertionError("must not read witness"); }
      @Override public void close() { throw new AssertionError("must not own read"); }
    };
    ApprovalExactSecretReader.Deadline deadline = new ApprovalExactSecretReader.Deadline() {};
    try (var context = new AnnotationConfigApplicationContext(ApprovalOwnerDefaults.class)) {
      var ownership = context.getBean(ApprovalOwnershipMetadataOwner.class);
      var network = context.getBean(ApprovalNetworkMetadataOwner.class);
      var secret = context.getBean(ApprovalSecretMetadataOwner.class);
      var exact = context.getBean(ApprovalExactSecretReader.class);
      assertInstanceOf(ApprovalOwnershipMetadataOwner.Unavailable.class, ownership.check(read, ownership(42, 7)));
      assertInstanceOf(ApprovalNetworkMetadataOwner.Unavailable.class, network.check(read, network(42)));
      assertInstanceOf(ApprovalSecretMetadataOwner.Unavailable.class, secret.metadata(read, secret(42)));
      assertInstanceOf(ApprovalExactSecretReader.Unavailable.class,
          exact.readExact(new ApprovalExactSecretReader.Request(42, "secret-sentinel", "v1", deadline)));
      assertInstanceOf(ApprovalOwnershipMetadataOwner.Unavailable.class, ownership.check(null, null));
      assertInstanceOf(ApprovalNetworkMetadataOwner.Unavailable.class, network.check(null, null));
      assertInstanceOf(ApprovalSecretMetadataOwner.Unavailable.class, secret.metadata(null, null));
      assertInstanceOf(ApprovalExactSecretReader.Unavailable.class, exact.readExact(null));
      for (Object owner : new Object[] {ownership, network, secret, exact}) {
        assertTrue(Arrays.stream(owner.getClass().getDeclaredConstructors())
            .allMatch(constructor -> constructor.getParameterCount() == 0));
        assertFalse(owner.getClass().getName().contains("Test"));
      }
    }
  }

  @Test void testOnlyHandleIllustratesClosureWithoutExposingBackingArray() {
    byte[] source = {1, 2, 3};
    TestBytes handle = new TestBytes(source);
    ApprovalExactSecretReader.Deadline deadline = new ApprovalExactSecretReader.Deadline() {};
    var request = new ApprovalExactSecretReader.Request(42, "secret-sentinel", "v1", deadline);
    var found = assertInstanceOf(ApprovalExactSecretReader.Found.class,
        ApprovalExactSecretReader.found(request, handle));
    source[0] = 99;
    assertEquals(3, found.bytes().length());
    assertEquals(1, found.bytes().byteAt(0));
    assertFalse(found.toString().contains("sentinel"));
    found.bytes().close();
    found.bytes().close();
    assertTrue(handle.ownedBufferCleared());
    assertThrows(IllegalStateException.class, found.bytes()::length);
    assertThrows(IllegalStateException.class, () -> found.bytes().byteAt(0));
    assertInstanceOf(ApprovalExactSecretReader.Unavailable.class, ApprovalExactSecretReader.found(null, null));
  }

  /** Fake used only by this test; it is not a production secret provider. */
  private static final class TestBytes implements ApprovalExactSecretReader.ExactSecretBytes {
    private final byte[] bytes;
    private boolean closed;
    private TestBytes(byte[] source) { this.bytes = source.clone(); }
    private void check() { if (closed) throw new IllegalStateException("CLOSED"); }
    @Override public int length() { check(); return bytes.length; }
    @Override public byte byteAt(int index) { check(); return bytes[index]; }
    @Override public void close() { Arrays.fill(bytes, (byte) 0); closed = true; }
    boolean ownedBufferCleared() {
      for (byte value : bytes) if (value != 0) return false;
      return true;
    }
    @Override public String toString() { return "TestBytes"; }
  }
}
