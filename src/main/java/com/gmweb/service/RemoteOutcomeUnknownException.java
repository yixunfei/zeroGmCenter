package com.gmweb.service;

/**
 * Raised when a remote side effect may or may not have been applied (timeout, connection
 * reset after send). Such a result must never be retried automatically; it is routed to
 * manual review so an operator confirms the real state (roadmap 4.4 / 4.9).
 */
public class RemoteOutcomeUnknownException extends RuntimeException {
  public RemoteOutcomeUnknownException(String message) {
    super(message);
  }

  public RemoteOutcomeUnknownException(String message, Throwable cause) {
    super(message, cause);
  }
}
