package com.gmweb.queryexecution.approval.decision;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import java.io.IOException;

/**
 * 严格审批裁决请求反序列化器（R3 §2.2）。
 *
 * <p>只接受根对象与 {@code approvalFingerprint} 一个字符串字段；JSON null 根/字段保留
 * null 供控制器映射 422 REQUIRED。未知字段、重复字段、非字符串值、非对象根与尾随内容
 * 一律在 JSON 边界拒绝（400），不依赖 Jackson 的宽松标量转字符串或全局未知字段配置。
 */
public final class ApprovalDecisionRequestDeserializer
    extends JsonDeserializer<ApprovalDecisionRequest> {

  private static final String FIELD = "approvalFingerprint";

  @Override
  public ApprovalDecisionRequest deserialize(JsonParser parser, DeserializationContext context)
      throws IOException {
    if (parser.currentToken() == JsonToken.VALUE_NULL) return null;
    if (parser.currentToken() != JsonToken.START_OBJECT)
      throw MismatchedInputException.from(
          parser, ApprovalDecisionRequest.class, "审批裁决请求必须是 JSON 对象");

    String fingerprint = null;
    boolean seen = false;
    while (parser.nextToken() != JsonToken.END_OBJECT) {
      if (parser.currentToken() != JsonToken.FIELD_NAME)
        throw MismatchedInputException.from(
            parser, ApprovalDecisionRequest.class, "审批裁决请求字段格式不正确");
      String field = parser.currentName();
      JsonToken value = parser.nextToken();
      if (!FIELD.equals(field))
        throw MismatchedInputException.from(
            parser, ApprovalDecisionRequest.class, "审批裁决请求包含未知字段");
      if (seen)
        throw MismatchedInputException.from(
            parser, ApprovalDecisionRequest.class, "审批裁决请求字段重复");
      seen = true;
      if (value == JsonToken.VALUE_STRING) fingerprint = parser.getText();
      else if (value != JsonToken.VALUE_NULL)
        throw MismatchedInputException.from(
            parser, ApprovalDecisionRequest.class, "approvalFingerprint 必须是字符串");
    }

    if (parser.nextToken() != null)
      throw MismatchedInputException.from(
          parser, ApprovalDecisionRequest.class, "审批裁决请求包含尾随内容");
    return new ApprovalDecisionRequest(fingerprint);
  }
}
