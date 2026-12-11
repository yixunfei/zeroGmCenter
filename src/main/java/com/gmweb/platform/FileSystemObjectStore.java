package com.gmweb.platform;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.time.Duration;
import java.util.UUID;

/**
 * Filesystem object store used for local development, single-node installs and air-gapped
 * deployments. Keys are sanitized so a crafted export key cannot escape the storage root.
 */
@Component
@ConditionalOnProperty(name = "app.platform.object-store.kind", havingValue = "FILESYSTEM", matchIfMissing = true)
public class FileSystemObjectStore implements ObjectStore {
  private static final Logger log = LoggerFactory.getLogger(FileSystemObjectStore.class);
  private final Path root;

  public FileSystemObjectStore(@Value("${app.platform.object-store.root:./target/object-store}") String root) {
    this.root = Paths.get(root).toAbsolutePath().normalize();
    try {
      Files.createDirectories(this.root);
    } catch (IOException e) {
      throw new IllegalStateException("Object store root is not writable: " + this.root, e);
    }
  }

  @Override
  public StoredObject put(String key, byte[] content, String contentType) {
    Path target = resolve(key);
    try {
      Files.createDirectories(target.getParent());
      Files.write(target, content, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
      return new StoredObject(key, content.length, contentType);
    } catch (IOException e) {
      throw new IllegalStateException("Object could not be written", e);
    }
  }

  @Override
  public InputStream open(String key) {
    return new ByteArrayInputStream(read(key));
  }

  @Override
  public byte[] read(String key) {
    try {
      return Files.readAllBytes(resolve(key));
    } catch (IOException e) {
      throw new IllegalArgumentException("Object not found: " + key);
    }
  }

  @Override
  public boolean exists(String key) {
    return Files.exists(resolve(key));
  }

  @Override
  public void delete(String key) {
    try {
      Files.deleteIfExists(resolve(key));
    } catch (IOException e) {
      log.warn("Object could not be deleted: {}", key);
    }
  }

  @Override
  public String signedUrl(String key, Duration ttl) {
    // A filesystem store has no external URL; the API streams the object itself with the
    // same short-lived token carried in the query string.
    return "/api/exports/download?key=" + java.net.URLEncoder.encode(key, java.nio.charset.StandardCharsets.UTF_8)
        + "&token=" + UUID.randomUUID();
  }

  @Override
  public String provider() {
    return "FILESYSTEM";
  }

  private Path resolve(String key) {
    if (key == null || key.isBlank() || key.contains("..") || key.contains("\\") || key.startsWith("/"))
      throw new IllegalArgumentException("Object key is invalid");
    Path resolved = root.resolve(key).normalize();
    if (!resolved.startsWith(root)) throw new IllegalArgumentException("Object key is invalid");
    return resolved;
  }
}
