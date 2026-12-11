package com.gmweb.approvaltarget.owner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.approvaltarget.config.ApprovalConfigDecoder;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Durable;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.DurableBackend;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.FencePermit;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.ConfigPayload;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.Mark;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Isolated, deliberately non-production JDBC state for the recovery simulation. */
final class ConfigSimulationJdbc implements DurableBackend, AutoCloseable {
  private static final String COLUMNS = "mark_bytes, semantic_bytes, floors_bytes, history_text, version_num";
  private final Settings settings;
  private final String namespace = "d01-" + UUID.randomUUID();
  private final Map<String, Long> connectionIds = new ConcurrentHashMap<>();
  final AtomicInteger opened = new AtomicInteger(), closed = new AtomicInteger();
  final AtomicInteger updates = new AtomicInteger(), rollbacks = new AtomicInteger(), casTransactions = new AtomicInteger();
  final AtomicInteger nextCasTransactions = new AtomicInteger();
  volatile boolean failAfterUpdate;
  private boolean created;

  record Settings(String url, String username, Path passwordFile) {
    static Settings fromEnvironment() {
      String descriptor = System.getenv("GM_CONFIG_SIMULATION");
      if (descriptor == null || descriptor.isBlank()) throw new IllegalStateException("GM_CONFIG_SIMULATION is required");
      try {
        var json = new ObjectMapper().readTree(Path.of(descriptor).toFile());
        String url = json.path("jdbcUrl").asText();
        String user = json.path("username").asText();
        String passwordFile = json.path("passwordFile").asText();
        if (!url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/gmweb_config_sim\\?.+")
            || !"config_sim".equals(user) || passwordFile.isBlank())
          throw new IllegalStateException("descriptor must identify the loopback CONFIG simulation schema and account");
        return new Settings(url, user, Path.of(passwordFile));
      } catch (IOException ex) { throw new IllegalStateException("cannot read CONFIG simulation descriptor", ex); }
    }
    Connection connect() throws SQLException {
      try { return DriverManager.getConnection(url, username, Files.readString(passwordFile)); }
      catch (IOException ex) { throw new IllegalStateException("cannot read simulation credential file", ex); }
    }
  }

  ConfigSimulationJdbc(Settings settings) { this.settings = settings; }

  void createEmpty() {
    tx("create", c -> {
      try (PreparedStatement s = c.prepareStatement("INSERT INTO config_state (namespace," + COLUMNS + ") VALUES (?,?,?,?,?,?)")) {
        s.setString(1, namespace);
        bind(s, 2, empty());
        if (s.executeUpdate() != 1) throw new SQLException("empty slot insert failed");
      }
      return null;
    });
    created = true;
  }

  static Durable empty() { return new Durable(null, null, Map.of(), "empty", 0); }

  @Override public Durable load() { return tx("load", c -> select(c, false)); }
  Durable readFresh() { return tx("verify", c -> select(c, false)); }
  long connectionId(String operation) { return connectionIds.getOrDefault(operation, -1L); }

  @Override public boolean compareAndSet(Durable expected, Durable next) {
    casTransactions.incrementAndGet();
    return tx("cas", c -> {
      Durable actual = select(c, true);
      if (!actual.equals(expected)) return false;
      if (expected.mark() != null) {
        if (!expected.equals(next)) throw new IllegalStateException("simulation supports only same-state confirmation");
      } else {
        if (!expected.equals(empty()) || next.mark() == null) throw new IllegalStateException("invalid bootstrap");
        write(c, next);
        if (failAfterUpdate) throw new IllegalStateException("injected failure after write");
      }
      return true;
    });
  }

  @Override public boolean commitNextAfterFence(FencePermit permit, Durable expected, Durable next) {
    nextCasTransactions.incrementAndGet();
    return tx("next-cas", c -> {
      Durable actual = select(c, true);
      if (permit == null || !permit.consume(expected, next)) throw new IllegalStateException("invalid fence permit");
      if (!actual.equals(expected)) return false;
      validateNext(expected, next, permit.parentDigest(), permit.revision());
      write(c, next);
      if (failAfterUpdate) throw new IllegalStateException("injected failure after write");
      return true;
    });
  }

  /** Validates only the explicit finite simulation, not an authenticated revision history. */
  private static void validateNext(Durable expected, Durable next, String parent, String revision) {
    Mark old = expected.mark(), replacement = next.mark();
    if (old == null || replacement == null || expected.bytes() == null || next.bytes() == null
        || !old.sourceId().equals(replacement.sourceId()) || !old.epoch().equals(replacement.epoch())
        || replacement.generation() != Math.addExact(old.generation(), 1)
        || !old.scopes().equals(replacement.scopes()) || !old.digest().equals(parent)
        || old.digest().equals(replacement.digest()) || expected.bytes().equals(next.bytes())
        || next.version() != Math.addExact(expected.version(), 1)
        || !next.history().equals(expected.history() + "|" + parent + "->" + replacement.digest() + ":" + revision))
      throw new IllegalStateException("invalid fenced transition");
    for (var floor : expected.floors().entrySet()) {
      Long retained = next.floors().get(floor.getKey());
      if (retained == null || retained < floor.getValue()) throw new IllegalStateException("floor regression");
    }
    var before = ApprovalConfigDecoder.decode(expected.bytes().bytesCopy()).tenants();
    var after = ApprovalConfigDecoder.decode(next.bytes().bytesCopy()).tenants();
    if (!before.keySet().equals(old.scopes().keySet()) || !after.keySet().equals(replacement.scopes().keySet()))
      throw new IllegalStateException("incomplete decoded domain");
    for (var entry : after.entrySet()) {
      var previous = before.get(entry.getKey());
      var current = entry.getValue();
      if (!replacement.scopes().get(entry.getKey()).equals(current.scopeId())
          || !old.scopes().get(entry.getKey()).equals(previous.scopeId())
          || previous.refDomain() != current.refDomain()
          || !(previous.fact() instanceof Present oldPresent) || !(current.fact() instanceof Present newPresent)
          || !newPresent.binding().revision().equals(revision)
          || oldPresent.binding().revision().equals(revision)) throw new IllegalStateException("invalid decoded transition");
    }
  }

  /** Independent transaction deliberately injects a competing persisted state for the race tests. */
  void compete(Durable expected, Durable replacement) {
    tx("competitor", c -> {
      if (!select(c, true).equals(expected)) throw new IllegalStateException("competitor baseline changed");
      write(c, replacement);
      return null;
    });
  }

  private Durable select(Connection c, boolean lock) throws SQLException {
    try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS + " FROM config_state WHERE namespace=?"
        + (lock ? " FOR UPDATE" : ""))) {
      s.setString(1, namespace);
      try (ResultSet r = s.executeQuery()) {
        if (!r.next()) throw new SQLException("simulation slot missing; it is not an authenticated empty slot");
        byte[] mark = r.getBytes(1), bytes = r.getBytes(2);
        if ((mark == null) != (bytes == null)) throw new SQLException("incomplete state");
        return new Durable(mark == null ? null : decodeMark(mark),
            bytes == null ? null : ConfigPayload.boundedCopy(bytes), decodeFloors(r.getBytes(3)),
            r.getString(4), r.getLong(5));
      }
    }
  }

  private void write(Connection c, Durable state) throws SQLException {
    try (PreparedStatement s = c.prepareStatement("UPDATE config_state SET mark_bytes=?, semantic_bytes=?,"
        + " floors_bytes=?, history_text=?, version_num=? WHERE namespace=?")) {
      bind(s, 1, state);
      s.setString(6, namespace);
      if (s.executeUpdate() != 1) throw new SQLException("simulation state update failed");
      updates.incrementAndGet();
    }
  }

  private static void bind(PreparedStatement s, int first, Durable d) throws SQLException {
    if (d.mark() == null) { s.setNull(first, Types.BLOB); s.setNull(first + 1, Types.BLOB); }
    else { s.setBytes(first, encodeMark(d.mark())); s.setBytes(first + 1, d.bytes().bytesCopy()); }
    s.setBytes(first + 2, encodeFloors(d.floors()));
    s.setString(first + 3, d.history());
    s.setLong(first + 4, d.version());
  }

  @FunctionalInterface private interface SqlWork<T> { T run(Connection connection) throws SQLException; }

  /** A transaction owns exactly one fresh connection; errors roll back before the connection closes. */
  private <T> T tx(String operation, SqlWork<T> work) {
    Connection connection = null;
    try {
      connection = settings.connect(); opened.incrementAndGet();
      try (Connection c = connection) {
        c.setAutoCommit(false);
        try {
          try (var s = c.createStatement(); var r = s.executeQuery("SELECT CONNECTION_ID()")) {
            if (!r.next()) throw new SQLException("missing connection id");
            connectionIds.put(operation, r.getLong(1));
          }
          T result = work.run(c);
          c.commit();
          return result;
        } catch (SQLException | RuntimeException | Error failure) {
          try { c.rollback(); rollbacks.incrementAndGet(); }
          catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
          throw failure;
        }
      }
    } catch (SQLException ex) { throw new IllegalStateException("CONFIG simulation database operation failed", ex); }
    finally {
      if (connection != null) {
        try { if (connection.isClosed()) closed.incrementAndGet(); }
        catch (SQLException ignored) { /* the test checks opened versus confirmed closed */ }
      }
    }
  }

  @Override public void close() {
    if (!created) return;
    tx("delete", c -> {
      try (PreparedStatement s = c.prepareStatement("DELETE FROM config_state WHERE namespace=?")) {
        s.setString(1, namespace);
        if (s.executeUpdate() != 1) throw new SQLException("simulation slot cleanup failed");
      }
      return null;
    });
    created = false;
  }

  private static byte[] encodeMark(Mark mark) {
    try {
      var bytes = new ByteArrayOutputStream(); var out = new DataOutputStream(bytes);
      out.writeUTF(mark.sourceId()); out.writeUTF(mark.epoch()); out.writeLong(mark.generation()); out.writeUTF(mark.digest());
      var scopes = new TreeMap<>(mark.scopes()); out.writeInt(scopes.size());
      for (var e : scopes.entrySet()) { out.writeLong(e.getKey()); out.writeUTF(e.getValue()); }
      out.flush(); return bytes.toByteArray();
    } catch (IOException ex) { throw new IllegalStateException(ex); }
  }

  private static Mark decodeMark(byte[] bytes) {
    try {
      var in = new DataInputStream(new ByteArrayInputStream(bytes));
      String source = in.readUTF(), epoch = in.readUTF(); long generation = in.readLong(); String digest = in.readUTF();
      int count = in.readInt(); if (count < 1 || count > 64) throw new IOException("invalid scope count");
      Map<Long, String> scopes = new TreeMap<>();
      for (int i = 0; i < count; i++) if (scopes.put(in.readLong(), in.readUTF()) != null) throw new IOException("duplicate scope");
      if (in.available() != 0) throw new IOException("trailing mark bytes");
      return new Mark(source, epoch, generation, digest, scopes);
    } catch (IOException ex) { throw new IllegalStateException("invalid stored mark", ex); }
  }

  private static byte[] encodeFloors(Map<Long, Long> floors) {
    try {
      var bytes = new ByteArrayOutputStream(); var out = new DataOutputStream(bytes);
      var sorted = new TreeMap<>(floors); out.writeInt(sorted.size());
      for (var e : sorted.entrySet()) { out.writeLong(e.getKey()); out.writeLong(e.getValue()); }
      out.flush(); return bytes.toByteArray();
    } catch (IOException ex) { throw new IllegalStateException(ex); }
  }

  private static Map<Long, Long> decodeFloors(byte[] bytes) {
    try {
      var in = new DataInputStream(new ByteArrayInputStream(bytes)); int count = in.readInt();
      if (count < 0 || count > 10000) throw new IOException("invalid floor count");
      Map<Long, Long> floors = new TreeMap<>();
      for (int i = 0; i < count; i++) if (floors.put(in.readLong(), in.readLong()) != null) throw new IOException("duplicate floor");
      if (in.available() != 0) throw new IOException("trailing floor bytes");
      return floors;
    } catch (IOException ex) { throw new IllegalStateException("invalid stored floors", ex); }
  }
}
