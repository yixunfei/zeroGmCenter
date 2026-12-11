package com.gmweb.queryexecution.approval.decision;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

/**
 * 审批裁决请求（R3 §2.2）：只允许一个字段，且只承载原始字符串。
 *
 * <p>DTO 不做格式校验，避免 Jackson/Bean Validation 把应为 422 的格式错误提前变成 400；
 * 未知字段、非字符串类型、坏 JSON 与尾随内容由 {@link ApprovalDecisionRequestDeserializer}
 * 在 JSON 边界拒绝。请求没有 reason、verdict、decidedFingerprint 或第二指纹。
 */
@JsonDeserialize(using = ApprovalDecisionRequestDeserializer.class)
public record ApprovalDecisionRequest(String approvalFingerprint) {}
