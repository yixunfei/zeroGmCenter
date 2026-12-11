package com.gmweb.service;

import com.gmweb.remote.RemoteHttpClient.RemoteHttpException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import reactor.core.publisher.Mono;

final class MailDelivery {
  private static final Set<Integer> REJECTION_CODES = Set.of(400, 401, 403, 404, 405, 410, 413, 415, 422);

  enum Outcome {
    SENT("SENT", null),
    PREPARATION_FAILED("FAILED", "邮件投递准备失败，尚未发送"),
    REJECTED("FAILED", "游戏接口拒绝了邮件投递"),
    UNKNOWN("MANUAL_REVIEW", "未取得明确的游戏投递结果，请核对原投递记录"),
    INTERRUPTED("MANUAL_REVIEW", "投递过程已中断，请核对原投递记录");

    final String status;
    final String note;

    Outcome(String status, String note) {
      this.status = status;
      this.note = note;
    }
  }

  private MailDelivery() {}

  static Outcome attempt(OperationRemoteAdapters adapters, Map<String, Object> body, String key) {
    if (key == null || key.isBlank()) return Outcome.PREPARATION_FAILED;
    Mono<Map> delivery;
    try {
      delivery = adapters.mail(body, key);
    } catch (RuntimeException preparationFailure) {
      return Outcome.PREPARATION_FAILED;
    }
    try {
      Map<?, ?> reply = delivery.block(Duration.ofSeconds(10));
      if (reply == null || reply.isEmpty()) return Outcome.UNKNOWN;
      if (Boolean.FALSE.equals(reply.get("accepted"))) return Outcome.REJECTED;
      if (Boolean.FALSE.equals(reply.get("success"))) return Outcome.UNKNOWN;
      return Outcome.SENT;
    } catch (RemoteHttpException failure) {
      return REJECTION_CODES.contains(failure.status) ? Outcome.REJECTED : Outcome.UNKNOWN;
    } catch (RuntimeException failure) {
      return Outcome.UNKNOWN;
    }
  }
}
