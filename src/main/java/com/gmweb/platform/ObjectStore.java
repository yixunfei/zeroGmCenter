package com.gmweb.platform;

import java.io.InputStream;
import java.time.Duration;

/**
 * Object storage for exports, diagnostic bundles and backups (roadmap 4.3/4.10).
 *
 * <p>The contract deliberately exposes short-lived signed reads rather than public URLs,
 * so an export link always expires and its download remains auditable.
 */
public interface ObjectStore {
  record StoredObject(String key, long size, String contentType) {}

  StoredObject put(String key, byte[] content, String contentType);

  InputStream open(String key);

  byte[] read(String key);

  boolean exists(String key);

  void delete(String key);

  /** Time-limited pre-signed URL for a browser download. */
  String signedUrl(String key, Duration ttl);

  String provider();
}
