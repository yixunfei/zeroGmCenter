package com.gmweb.queryexecution;

import com.gmweb.datasource.ConnectionFailure;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
public class QuerySessions {
  public record Page(
      String cursor,
      int sequence,
      DatasetStream.Batch batch,
      long returnedRows,
      Instant expiresAt) {}

  static final class PageInProgress extends IllegalStateException {
    PageInProgress() {
      super("上一页仍在读取，请勿重复翻页");
    }
  }

  private record Owner(long tenant, String actor) {}

  private static final class Entry {
    final Owner owner;
    final long started = System.currentTimeMillis();
    final AtomicBoolean reading = new AtomicBoolean();
    final AtomicBoolean closed = new AtomicBoolean();
    volatile long touched = started;
    volatile DatasetStream stream;
    long returned;
    Page last;
    final int size;

    Entry(Owner owner, int size) {
      this.owner = owner;
      this.size = size;
    }
  }

  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  private final DatasetStreamFactory factory;
  private final AuditService audit;

  public QuerySessions(DatasetStreamFactory factory, AuditService audit) {
    this.factory = factory;
    this.audit = audit;
  }

  public Page open(long dataset, PreviewRequest request, ExecutionStamp stamp, Runnable guard) {
    Owner owner = owner();
    String token = UUID.randomUUID().toString();
    Entry entry = new Entry(owner, request.limit());
    synchronized (entries) {
      if (entries.size() >= 24
          || entries.values().stream().filter(item -> item.owner.equals(owner)).count() >= 3)
        throw new IllegalStateException("活跃查询已达上限，请关闭已有查询或稍后重试");
      entries.put(token, entry);
    }
    try {
      entry.stream = factory.open(dataset, request, stamp, () -> {
        if (entry.closed.get()) throw new IllegalStateException("查询会话已过期");
        guard.run();
      });
      if (entry.closed.get()) {
        entry.stream.close();
        throw new IllegalStateException("查询会话已过期");
      }
      audit.record(
          owner.actor(),
          "DATASET_CURSOR_OPENED",
          String.valueOf(dataset),
          "pageSize=" + request.limit());
      return next(token, 0);
    } catch (RuntimeException failure) {
      release(token, entry);
      throw failure;
    }
  }

  public Page next(String token, int sequence) {
    Entry entry = require(token);
    if (!entry.reading.compareAndSet(false, true)) throw new PageInProgress();
    try {
      entry.touched = System.currentTimeMillis();
      entry.stream.validate();
      if (entry.last != null && sequence == entry.last.sequence()) {
        requireOpen(entry);
        return entry.last;
      }
      if (sequence != (entry.last == null ? 0 : entry.last.sequence() + 1))
        throw new IllegalArgumentException("翻页序号不连续，请重新运行");
      if (entry.last != null && !entry.last.batch().hasMore())
        throw new IllegalStateException("全部结果已经读取");
      var batch = entry.stream.next(entry.size, 100_000);
      requireOpen(entry);
      entry.returned += batch.rows().size();
      entry.touched = System.currentTimeMillis();
      entry.last =
          new Page(
              token,
              sequence,
              batch,
              entry.returned,
              Instant.ofEpochMilli(Math.min(entry.started + 600_000, entry.touched + 120_000)));
      return entry.last;
    } catch (RuntimeException failure) {
      release(token, entry);
      throw failure;
    } catch (Exception failure) {
      release(token, entry);
      throw new ConnectionFailure();
    } finally {
      entry.reading.set(false);
    }
  }

  public void close(String token) {
    Entry entry = entries.get(token);
    if (entry == null) return;
    if (!entry.owner.equals(owner())) throw new AccessDeniedException("无权关闭此查询");
    if (release(token, entry))
      audit.record(
          entry.owner.actor(), "DATASET_CURSOR_CLOSED", "query", "returnedRows=" + entry.returned);
  }

  private Entry require(String token) {
    Entry entry = entries.get(token);
    if (entry == null) throw new IllegalStateException("查询会话已关闭或过期，请重新运行");
    if (!entry.owner.equals(owner())) throw new AccessDeniedException("无权访问此查询会话");
    if (expired(entry)) {
      release(token, entry);
      throw new IllegalStateException("查询会话已过期，请重新运行");
    }
    return entry;
  }

  private void requireOpen(Entry entry) {
    if (entry.closed.get()) throw new IllegalStateException("查询已关闭或超过最长执行时间");
  }

  private Owner owner() {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !auth.isAuthenticated()) throw new AccessDeniedException("请重新登录");
    return new Owner(TenantContext.require(), auth.getName());
  }

  private boolean expired(Entry entry) {
    long now = System.currentTimeMillis();
    return now - entry.started > 600_000 || (!entry.reading.get() && now - entry.touched > 120_000);
  }

  private boolean release(String token, Entry entry) {
    if (!entry.closed.compareAndSet(false, true)) return false;
    entries.remove(token, entry);
    DatasetStream stream = entry.stream;
    if (stream != null) stream.close();
    return true;
  }

  @Scheduled(fixedDelay = 15000)
  public void expire() {
    entries.forEach(
        (token, entry) -> {
          if (expired(entry)) release(token, entry);
        });
  }

  @PreDestroy
  public void shutdown() {
    entries.forEach(this::release);
  }
}
