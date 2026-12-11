package com.gmweb.queryexecution;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Directory-scoped leases whose liveness is determined by the owner's open file lock. */
final class SharedDirectoryLeaseLedger {
  private static final System.Logger LOG = System.getLogger(SharedDirectoryLeaseLedger.class.getName());
  private static final Object LOCAL_GATE = new Object();
  // Closing a second channel can drop this process's lock on some kernels.
  private static final Map<Path, byte[]> LOCAL_LEASES = new HashMap<>();
  private static final Pattern LEASE_NAME = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.lease");

  private final Path directory;
  private final int payloadSize;

  SharedDirectoryLeaseLedger(Path directory, int payloadSize) throws IOException {
    this.directory = Files.createDirectories(directory).toRealPath();
    this.payloadSize = payloadSize;
  }

  void initialize(IoAction action) throws IOException {
    synchronized (LOCAL_GATE) {
      try (var channel = openGate(); var ignored = channel.lock()) {
        action.run();
      }
    }
  }

  Runnable reserve(byte[] payload, ReservationCheck check) throws IOException {
    if (payload.length != payloadSize) throw new IllegalArgumentException("Invalid lease payload size");
    synchronized (LOCAL_GATE) {
      Runnable lease = null;
      try (var channel = openGate(); var ignored = channel.lock()) {
        check.requireAvailable(activePayloads());
        lease = openLease(payload.clone());
      } catch (IOException | RuntimeException | Error failure) {
        if (lease != null) lease.run();
        throw failure;
      }
      return lease;
    }
  }

  List<byte[]> localPayloads() {
    synchronized (LOCAL_GATE) {
      return LOCAL_LEASES.entrySet().stream().filter(entry -> entry.getKey().getParent().equals(directory))
          .map(entry -> entry.getValue().clone()).toList();
    }
  }

  private FileChannel openGate() throws IOException {
    return FileChannel.open(directory.resolve("gate"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
  }

  private List<byte[]> activePayloads() throws IOException {
    List<byte[]> active = new ArrayList<>();
    try (var leases = Files.newDirectoryStream(directory, "*.lease")) {
      for (Path path : leases) {
        if (!LEASE_NAME.matcher(path.getFileName().toString()).matches()) continue;
        byte[] owned = LOCAL_LEASES.get(path);
        byte[] payload = owned == null ? readOrReclaim(path) : owned.clone();
        if (payload != null) active.add(payload);
      }
    }
    return active;
  }

  private byte[] readOrReclaim(Path path) throws IOException {
    try (var channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      FileLock expired = channel.tryLock(payloadSize, 1L, false);
      if (expired == null) return readPayload(channel);
      expired.close();
    } catch (NoSuchFileException releasedConcurrently) {
      return null;
    }
    Files.deleteIfExists(path);
    return null;
  }

  private byte[] readPayload(FileChannel channel) throws IOException {
    ByteBuffer bytes = ByteBuffer.allocate(payloadSize);
    while (bytes.hasRemaining()) {
      if (channel.read(bytes) == -1) throw new IOException("共享预约记录不完整");
    }
    return bytes.array();
  }

  private Runnable openLease(byte[] payload) throws IOException {
    Path path = directory.resolve(UUID.randomUUID() + ".lease");
    var channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    try {
      ByteBuffer record = ByteBuffer.allocate(payloadSize + 1).put(payload).put((byte) 0).flip();
      while (record.hasRemaining()) channel.write(record);
      // Windows mandatory locks leave the payload bytes readable to other clients.
      channel.lock(payloadSize, 1L, false);
      channel.force(true);
      LOCAL_LEASES.put(path, payload);
      return () -> closeLease(path, channel);
    } catch (IOException | RuntimeException | Error failure) {
      closeLease(path, channel);
      throw failure;
    }
  }

  private static void closeLease(Path path, FileChannel channel) {
    synchronized (LOCAL_GATE) {
      try {
        channel.close();
        LOCAL_LEASES.remove(path);
        Files.deleteIfExists(path);
      } catch (IOException failure) {
        if (!channel.isOpen()) LOCAL_LEASES.remove(path);
        LOG.log(System.Logger.Level.WARNING, "共享预约清理失败，下一次预约将重查文件锁");
      }
    }
  }

  @FunctionalInterface interface IoAction { void run() throws IOException; }

  @FunctionalInterface interface ReservationCheck { void requireAvailable(List<byte[]> active) throws IOException; }
}
