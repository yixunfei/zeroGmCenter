package com.gmweb.approvaltarget.owner;

/** Public failure carries no source, cause, suppression or stack information. */
public final class ConfigReadException extends RuntimeException {
  ConfigReadException() { super("CONFIG_UNAVAILABLE", null, false, false); }
  public String code() { return "CONFIG_UNAVAILABLE"; }
  @Override public String toString() { return "ConfigReadException"; }
}
