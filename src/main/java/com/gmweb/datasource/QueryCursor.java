package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.*;
import java.util.*;

/** One forward-only external query. Implementations own and release their native resources. */
public interface QueryCursor extends AutoCloseable {
  List<Field> fields();
  String consistency();
  Map<String, Object> next() throws Exception;
  /**
   * Whether discovering whether more rows exist would cost a new page request. Page-based cursors
   * answer true only while their local buffer is drained and the protocol end is unconfirmed.
   * DatasetStream uses this to refuse a batch whose caller row budget is exactly reached: it must
   * neither issue that page request nor report an unconfirmed read as complete. Cursors whose
   * next() is locally cheap (buffered or statement-scoped) return false and keep the
   * lookahead-then-decide semantics.
   */
  default boolean probeNeedsNewPageRequest() {
    return false;
  }

  /**
   * Whether a null returned by {@link #next()} certifies a complete read confirmed by the source
   * protocol. The default is true: for statement- or aggregate-scoped database cursors, plain
   * exhaustion is the completeness proof. The registered HTTP page/pageSize cursor overrides this:
   * null certifies completion only after the explicit end marker ({@code hasNext=false}), never
   * after an early close, a cancellation or an incomplete abort. Callers that publish a full
   * result (continuous reads, export jobs) must consult this before declaring success, so a
   * cursor without a confirmed end can never masquerade as a complete read.
   */
  default boolean confirmsCompleteRead() {
    return true;
  }
  @Override void close() throws Exception;
}
