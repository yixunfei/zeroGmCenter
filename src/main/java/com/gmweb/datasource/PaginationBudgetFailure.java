package com.gmweb.datasource;

/**
 * Trusted budget termination of a registered HTTP page/pageSize read (requests, rows, bytes or
 * wall clock). Unlike a connection failure it keeps its fixed, safety-reviewed Chinese message
 * through the stream and session boundary, so the UI can tell the admin that the registered
 * pagination budget — not the address, TLS or credentials — stopped the read and that the
 * registration or the query range can be adjusted. It never carries remote payloads, URLs or
 * driver details.
 */
public class PaginationBudgetFailure extends IllegalStateException {
  public PaginationBudgetFailure(String message) {
    super(message);
  }
}
