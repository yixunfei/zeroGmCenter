package com.gmweb.queryexecution;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;

/** A filesystem budget shared by workers on a mount with cross-client file locks. */
final class SharedExportStorageBudget {
  private final Path root;
  private final Path directory;
  private final SharedDirectoryLeaseLedger ledger;
  private final long limit;

  SharedExportStorageBudget(Path root, long limit) throws IOException {
    this.root = root;
    this.directory = root.resolve(".export-reservations");
    this.ledger = new SharedDirectoryLeaseLedger(directory, Long.BYTES);
    this.limit = limit;
    ledger.initialize(this::verifyLimit);
  }

  Runnable reserve(long amount) throws IOException {
    if (amount < 1) throw new IllegalArgumentException("导出预算无效");
    return ledger.reserve(ByteBuffer.allocate(Long.BYTES).putLong(amount).array(), active -> {
      // Read leases before file sizes. A disappeared lease belongs to a closed writer,
      // whose published or orphaned bytes are included in the later file scan.
      long pending = amount;
      for (byte[] payload : active) {
        long reserved = reservationBytes(payload);
        if (reserved <= 0) throw new IOException("共享导出预约记录无效");
        pending = Math.addExact(pending, reserved);
      }
      long used = currentFileBytes();
      if (pending > limit || used > limit - pending
          || Files.getFileStore(root).getUsableSpace() < pending) {
        throw new IllegalStateException("导出存储空间不足，请清理已过期文件或扩容");
      }
    });
  }

  long localReservedBytes() {
    return ledger.localPayloads().stream().mapToLong(SharedExportStorageBudget::reservationBytes).sum();
  }

  private void verifyLimit() throws IOException {
    Path configured = directory.resolve("limit");
    String expected = Long.toString(limit);
    if (Files.notExists(configured)) {
      Path staging = Files.createTempFile(directory, "limit-", ".tmp");
      try {
        Files.writeString(staging, expected);
        Files.move(staging, configured, StandardCopyOption.ATOMIC_MOVE);
      } finally {
        Files.deleteIfExists(staging);
      }
    }
    if (!expected.equals(Files.readString(configured))) {
      throw new IllegalArgumentException("共享导出目录的存储预算与当前配置不一致");
    }
  }

  private static long reservationBytes(byte[] payload) {
    return ByteBuffer.wrap(payload).getLong();
  }

  private long currentFileBytes() throws IOException {
    long total = 0;
    try (var files = Files.newDirectoryStream(root)) {
      for (Path file : files) {
        try {
          var attributes = Files.readAttributes(file, BasicFileAttributes.class);
          if (attributes.isRegularFile()) total = Math.addExact(total, attributes.size());
        } catch (NoSuchFileException movedOrDeleted) {
          // An in-flight rename remains covered by its lease. Expiration only frees bytes.
        }
      }
    }
    return total;
  }
}
