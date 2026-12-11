package com.gmweb.datasource;

/** Never expose driver messages: URIs, authentication and SQL text can occur in nested causes. */
public final class ConnectionFailure extends IllegalStateException {
  public ConnectionFailure() { super("连接或读取失败，请检查地址、TLS、账号权限和超时设置；原始驱动信息已隐藏"); }
}
