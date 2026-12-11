package com.gmweb.queryexecution.approval.decision;

import com.gmweb.queryexecution.ExportApprovalDecisionUnavailableException;
import com.gmweb.queryexecution.approval.ApprovedTtlPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * P-3 裁决端点可用性（R3 §5.2）。
 *
 * <p>启动时按 {@link ApprovedTtlPolicy} 解析唯一属性并记录一行 ENABLED/DISABLED + 受控
 * reason；缺失/非法/非正数不 fail-fast，受理、worker、清扫、pending/详情继续启动。
 * 请求门禁在调用内核前执行；不记录或回显原始属性值。
 */
@Component
public class ApprovalDecisionAvailability {

  private static final Logger log = LoggerFactory.getLogger(ApprovalDecisionAvailability.class);

  private final ApprovedTtlPolicy.Result state;

  public ApprovalDecisionAvailability(
      @Value("${app.platform.query.approval-approved-ttl-seconds:}") String approvedTtlProperty) {
    this.state = ApprovedTtlPolicy.parse(approvedTtlProperty);
    if (state instanceof ApprovedTtlPolicy.Configured)
      log.info("approval-decision-endpoint=ENABLED");
    else
      log.warn(
          "approval-decision-endpoint=DISABLED reason={}",
          ((ApprovedTtlPolicy.Unavailable) state).reason().name());
  }

  public boolean available() {
    return state instanceof ApprovedTtlPolicy.Configured;
  }

  public String reasonCode() {
    return state instanceof ApprovedTtlPolicy.Unavailable unavailable
        ? unavailable.reason().name()
        : "CONFIGURED";
  }

  /** 请求门禁：不可用时在触行前失败；消息固定，不含属性原值。 */
  public void requireAvailable() {
    if (state instanceof ApprovedTtlPolicy.Unavailable unavailable)
      throw new ExportApprovalDecisionUnavailableException(unavailable.message());
  }
}
