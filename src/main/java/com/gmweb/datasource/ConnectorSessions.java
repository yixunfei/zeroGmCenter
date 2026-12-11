package com.gmweb.datasource;

import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Client ownership with leases: retiring a configuration never closes an in-flight request. */
@Component
public class ConnectorSessions {
  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  private boolean closed;

  public synchronized Lease acquire(String key, Supplier<DataConnector.Session> factory) {
    if (closed) throw new IllegalStateException("数据连接管理器已关闭");
    Entry entry = entries.get(key);
    if (entry == null) {
      if (entries.size() >= 64) throw new IllegalStateException("活跃数据连接已达上限，请稍后重试");
      entry = new Entry(factory.get());
      entries.put(key, entry);
    }
    entry.users++;
    entry.lastUsed = System.currentTimeMillis();
    return new Lease(this, entry);
  }

  public synchronized void invalidate(long tenant, long source) {
    String prefix = tenant + ":" + source + ":";
    entries.entrySet().removeIf(item -> {
      if (!item.getKey().startsWith(prefix)) return false;
      retire(item.getValue()); return true;
    });
  }

  @Scheduled(fixedDelay = 60000)
  public synchronized void evictIdle() {
    long cutoff = System.currentTimeMillis() - 600000;
    entries.entrySet().removeIf(item -> {
      if (item.getValue().users != 0 || item.getValue().lastUsed >= cutoff) return false;
      retire(item.getValue()); return true;
    });
  }

  private void retire(Entry entry) { entry.retired = true; if (entry.users == 0) close(entry); }
  private void close(Entry entry) {
    try { entry.session.close(); }
    catch (Exception ignored) { /* Resource close errors must not leak endpoint credentials. */ }
  }
  private synchronized void release(Entry entry) {
    entry.users--;
    entry.lastUsed = System.currentTimeMillis();
    if (entry.retired && entry.users == 0) close(entry);
  }
  @PreDestroy public synchronized void shutdown() {
    closed = true;
    entries.values().forEach(this::retire);
    entries.clear();
  }
  private static final class Entry {
    final DataConnector.Session session;
    int users;
    long lastUsed;
    boolean retired;
    Entry(DataConnector.Session session) { this.session = session; }
  }
  public static final class Lease implements AutoCloseable {
    private final ConnectorSessions owner;
    private final Entry entry;
    private boolean closed;
    Lease(ConnectorSessions owner, Entry entry) { this.owner = owner; this.entry = entry; }
    public DataConnector.Session session() { return entry.session; }
    @Override public synchronized void close() { if (!closed) { closed = true; owner.release(entry); } }
  }
}
