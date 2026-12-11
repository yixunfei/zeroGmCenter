package com.gmweb.service;

/** Raised when a remote call failed in a way that is safe to retry with the same idempotency key. */
public class RemoteRetryableException extends RuntimeException {
  public RemoteRetryableException(String message) {
    super(message);
  }

  public RemoteRetryableException(String message, Throwable cause) {
    super(message, cause);
  }
}
