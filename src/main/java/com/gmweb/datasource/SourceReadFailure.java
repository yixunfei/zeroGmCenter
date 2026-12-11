package com.gmweb.datasource;

import com.mongodb.MongoExecutionTimeoutException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.sql.SQLTimeoutException;
import java.util.concurrent.TimeoutException;

/** Controlled source-read status with no driver messages or source identifiers. */
public final class SourceReadFailure extends IllegalStateException {
  public enum Reason { TIMEOUT, PARTIAL, SCHEMA_DRIFT }

  private final Reason reason;

  public SourceReadFailure(Reason reason) {
    super(switch (reason) {
      case TIMEOUT -> "查询超时，请缩小筛选范围后重试";
      case PARTIAL -> "部分分片读取失败，请缩小查询范围后重试";
      case SCHEMA_DRIFT -> "数据源字段结构已变化，请核对字段后重新预览";
    });
    this.reason = reason;
  }

  public Reason reason() { return reason; }

  public static IllegalStateException safe(Exception failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
      if (cause instanceof SourceReadFailure controlled) return controlled;
      if (cause instanceof SQLTimeoutException || cause instanceof MongoExecutionTimeoutException
          || cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException || cause instanceof TimeoutException)
        return new SourceReadFailure(Reason.TIMEOUT);
    }
    return new ConnectionFailure();
  }
}
