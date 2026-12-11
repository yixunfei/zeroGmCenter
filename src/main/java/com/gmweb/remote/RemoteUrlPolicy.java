package com.gmweb.remote;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;
import java.util.Set;

/** Resolves and validates every destination immediately before a remote request. */
@Component
public class RemoteUrlPolicy {
  private static final Set<String> METADATA_HOSTS = Set.of(
      "metadata.google.internal", "metadata", "instance-data.ec2.internal",
      "metadata.azure.internal", "metadata.azure.com");
  private final boolean allowPrivate;

  public RemoteUrlPolicy(@Value("${app.dynamic-api.allow-private:false}") boolean allowPrivate) {
    this.allowPrivate = allowPrivate;
  }

  /** Performs a fresh, fail-closed DNS resolution and returns the parsed URI. */
  public URI validate(String value) {
    URI uri;
    try {
      uri = URI.create(value);
    } catch (Exception e) {
      throw new IllegalArgumentException("Remote URL is invalid");
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    String host = uri.getHost();
    if (!Set.of("http", "https").contains(scheme) || host == null || host.isBlank()
        || uri.getUserInfo() != null || uri.getFragment() != null) {
      throw new IllegalArgumentException("Remote URL is invalid");
    }
    String normalized = host.toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
    if (METADATA_HOSTS.contains(normalized) || normalized.equals("169.254.169.254")) {
      throw new IllegalArgumentException("Remote URL target is not allowed");
    }
    if (!allowPrivate && (normalized.equals("localhost") || normalized.endsWith(".local"))) {
      throw new IllegalArgumentException("Remote URL target is not allowed");
    }
    final InetAddress[] addresses;
    try {
      addresses = InetAddress.getAllByName(host);
    } catch (Exception e) {
      throw new IllegalArgumentException("Remote URL host could not be resolved");
    }
    if (addresses.length == 0) throw new IllegalArgumentException("Remote URL host could not be resolved");
    for (InetAddress address : addresses) {
      if (isMetadata(address) || (!allowPrivate && isPrivate(address))) {
        throw new IllegalArgumentException("Remote URL target is not allowed");
      }
    }
    return uri;
  }

  private boolean isPrivate(InetAddress a) {
    return a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
        || a.isSiteLocalAddress() || a.isMulticastAddress() || isIpv4Mapped(a);
  }

  private boolean isMetadata(InetAddress a) {
    return "169.254.169.254".equals(a.getHostAddress()) || "fd00:ec2::254".equalsIgnoreCase(a.getHostAddress());
  }

  private boolean isIpv4Mapped(InetAddress a) {
    if (!(a instanceof Inet6Address)) return false;
    byte[] b = a.getAddress();
    for (int i = 0; i < 10; i++) if (b[i] != 0) return false;
    return b[10] == (byte) 0xff && b[11] == (byte) 0xff;
  }
}
