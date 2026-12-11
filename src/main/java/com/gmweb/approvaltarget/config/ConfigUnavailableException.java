package com.gmweb.approvaltarget.config;

/** Decoding could not establish a complete, consistent structural projection. */
public final class ConfigUnavailableException extends RuntimeException {
  ConfigUnavailableException() { super("CONFIG_UNAVAILABLE", null, false, false); }
  public String code() { return "CONFIG_UNAVAILABLE"; }
  @Override public String toString() { return "ConfigUnavailableException"; }
}
