package com.gmweb.queryexecution;

import com.gmweb.security.TenantContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ExecutionPermits {
  private static final int TOTAL_LIMIT = 24;
  private static final int OWNER_LIMIT = 4;
  private static final String AT_CAPACITY = "查询与导出并发达到上限，请稍后重试";

  private final SharedDirectoryLeaseLedger shared;
  private final Map<String, Integer> owners = new HashMap<>();
  private int total;

  @Autowired
  public ExecutionPermits(
      @Value("${app.data-platform.export.directory:./data/dataset-exports}") String directory,
      @Value("${app.data-platform.execution.shared-permits:false}") boolean useSharedPermits)
      throws IOException {
    shared = useSharedPermits
        ? new SharedDirectoryLeaseLedger(Path.of(directory).resolve(".execution-permits"), 32) : null;
  }

  public ExecutionPermits() {
    shared = null;
  }

  public synchronized Runnable acquire() {
    String key = TenantContext.require() + ":" + DatasetJobService.actor();
    if (shared != null) return acquireShared(key);
    if (total >= TOTAL_LIMIT || owners.getOrDefault(key, 0) >= OWNER_LIMIT)
      throw new IllegalStateException(AT_CAPACITY);
    total++;
    owners.merge(key, 1, Integer::sum);
    AtomicBoolean released = new AtomicBoolean();
    return () -> {
      synchronized (this) {
        if (released.compareAndSet(false, true)) {
          total--;
          owners.compute(key, (ignored, count) -> count == null || count <= 1 ? null : count - 1);
        }
      }
    };
  }

  private Runnable acquireShared(String owner) {
    byte[] digest = ownerDigest(owner);
    try {
      return shared.reserve(digest, active -> {
        if (active.size() >= TOTAL_LIMIT
            || active.stream().filter(item -> Arrays.equals(item, digest)).count() >= OWNER_LIMIT)
          throw new IllegalStateException(AT_CAPACITY);
      });
    } catch (IOException unavailable) {
      throw new IllegalStateException("共享执行并发预算暂不可用，请稍后重试", unavailable);
    }
  }

  private static byte[] ownerDigest(String owner) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(owner.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
