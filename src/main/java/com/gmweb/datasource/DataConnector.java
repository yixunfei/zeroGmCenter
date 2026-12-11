package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.*;
import java.util.List;

public interface DataConnector {
  ConnectorType type();
  Capability capability();
  Session open(ConnectionSettings settings, String password, long tenantId) throws Exception;

  interface PreparedPreviewSession extends Session {
    /** Prepares a single preview attempt. The reader is usable only when dispatch leases the same session. */
    PreparedPreview preparePreview(ReadRequest request) throws Exception;
  }

  record PreparedPreview(List<Field> fields, PreviewReader reader) {
    public PreparedPreview {
      fields = List.copyOf(fields);
    }
  }

  @FunctionalInterface
  interface PreviewReader {
    ReadResult read(ReadRequest request) throws Exception;
  }

  interface Session extends AutoCloseable {
    Probe probe() throws Exception;
    List<DataObject> objects() throws Exception;
    List<Field> fields(String namespace, String object) throws Exception;
    ReadResult read(ReadRequest request) throws Exception;
    /**
     * Executes a preview after this same session inspected the requested object in the current attempt.
     * Adapters may reuse those fields, or run their normal reader when mapping requires other evidence.
     */
    default ReadResult readPreview(ReadRequest request, List<Field> inspectedFields) throws Exception {
      return read(request);
    }
    default QueryCursor openCursor(ReadRequest request) throws Exception {
      throw new IllegalArgumentException("此来源尚未配置完整分页，不能执行连续读取或全量导出");
    }
    /**
     * Continuous read with an execution-layer guard. JDBC checks it before dispatch. HTTP
     * pagination checks it before every page request and aborts incompletely on refusal.
     * The execution layer also revalidates at each batch boundary.
     */
    default QueryCursor openCursor(ReadRequest request, Runnable guard) throws Exception {
      return openCursor(request);
    }
    /**
     * H05-VERIFIED-CURSOR-IMPLEMENTATION (design H05 r6 §1.2; R2 fixes GUARD-01/EVIDENCE-01):
     * multi-target row read that trusts only server-frozen evidence. Compiles the detail SELECT
     * strictly from {@code compileMetadata} (no extra fields/objects/probe call), dispatches at
     * most one row query, and compares the real result metadata (JDBC: ResultSetMetaData) with
     * {@code expectedResultFields} — count, order, name, ValueType, nativeType, nullable — before
     * the first row may reach the caller. The caller's two evidence lists must agree with each
     * other and with the SELECT projection before any connection; disagreements are typed
     * rejections, never post-dispatch drift. {@code guard} carries the caller's cancellation,
     * deadline and dependency checks and must run before the connection, before the row query and
     * before the cursor is handed over; a guard refusal never delivers a readable cursor,
     * outranks other failures and keeps the guard exception's own identity and cause — the open's
     * zero/one row-query fact stays available through a typed attached channel instead of being
     * inferred from call counts. The default is the capability boundary of this connector: a
     * typed rejection before any connection or row query, never a fallback to openCursor or read.
     */
    default QueryCursor openVerifiedCursor(ReadRequest request, List<Field> compileMetadata,
        List<Field> expectedResultFields, Runnable guard) throws Exception {
      throw new VerifiedCursorException(VerifiedCursorException.Reason.UNSUPPORTED, false);
    }
    /**
     * H05-MULTI-TARGET-READ-ORDERED / R1 (design r6 §1.2): read-only uniqueness evidence of one physical object,
     * used by the ORDERED describe stage to admit a stable key. One call is at most one physical round trip and must
     * be a bounded, read-only metadata query; it never scans data rows and never writes. The returned list holds one
     * entry per PRIMARY KEY or UNIQUE constraint actually registered on the object, or {@code null} when this
     * connector cannot prove uniqueness at all. The default is the capability boundary of every other connector: the
     * ORDERED request is refused before any row query instead of being silently read as unordered.
     */
    default List<UniqueKeyEvidence> uniqueKeys(String namespace, String object) throws Exception {
      throw new UnsupportedOperationException("此来源不支持稳定键唯一性证据");
    }
    @Override void close() throws Exception;
  }
}
