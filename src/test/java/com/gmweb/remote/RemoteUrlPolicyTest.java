package com.gmweb.remote;

import org.junit.jupiter.api.Test;
import java.net.InetAddress;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RemoteUrlPolicyTest {
  private final RemoteUrlPolicy policy = new RemoteUrlPolicy(false);
  private final RemoteUrlPolicy privateAllowed = new RemoteUrlPolicy(true);

  @Test void rejectsLoopbackPrivateLinkLocalAndMetadataTargets() {
    for (String host : new String[]{"localhost", "127.0.0.1", "[::1]", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.1.1", "169.254.169.254", "metadata.google.internal"}) {
      assertThatThrownBy(() -> policy.validate("http://" + host + "/secret"))
          .as("host %s", host).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test void rejectsIpv4MappedIpv6LoopbackAndPrivateAddresses() {
    assertThatThrownBy(() -> policy.validate("http://[::ffff:127.0.0.1]/"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> policy.validate("http://[::ffff:10.0.0.1]/"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test void rejectsUnresolvableHostsAndAllowsPrivateOnlyWhenExplicitlyConfigured() {
    assertThatThrownBy(() -> policy.validate("http://does-not-exist.invalid/"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("could not be resolved");
    // Explicit opt-in is used by local MockWebServer-backed integration tests.
    privateAllowed.validate("http://127.0.0.1:1/");
  }

  @Test void rejectsUnsafeUrlShapes() {
    for (String url : new String[]{"file:///etc/passwd", "http://user:pass@example.com/", "http://example.com/#secret"}) {
      assertThatThrownBy(() -> policy.validate(url)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test void publicAddressResolves() {
    String publicHost = InetAddress.getLoopbackAddress().isLoopbackAddress() ? "example.com" : "example.com";
    privateAllowed.validate("https://" + publicHost + "/");
  }
}
