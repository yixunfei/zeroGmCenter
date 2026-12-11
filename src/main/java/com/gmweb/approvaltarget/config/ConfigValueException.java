package com.gmweb.approvaltarget.config;

/** A fixed diagnostic for invalid value construction, without input or a stack trace. */
public final class ConfigValueException extends RuntimeException {
  public ConfigValueException() { super("CONFIG_INVALID", null, false, false); }
  public String code() { return "CONFIG_INVALID"; }
  @Override public String toString() { return "ConfigValueException"; }
}
