package com.gmweb.queryexecution.approval;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * 规则版本显式门禁最小配置上下文测试（H20-ADMISSION-WIRING-RULES-VERSION-01）：
 * 生产配置不再有隐式缺省 policy-test-v1——缺失或空白一律构造失败关闭（fail fast），
 * 受理门不运行无版本规则；显式提供版本才构造成功并可读回。ApplicationContextRunner
 * 不加载 application.properties/yml，因此缺失用例真实反映"部署未提供任何版本来源"。
 */
class ExportAdmissionRulesConfigTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(ExportApprovalAdmissionRules.class);

  @Test
  void missingRulesVersionFailsClosed() {
    runner.run(context -> {
      assertThat(context).hasFailed();
      assertThat(context.getStartupFailure())
          .hasStackTraceContaining("审批规则版本未配置：受理门失败关闭，禁止无版本受理");
    });
  }

  @Test
  void blankRulesVersionFailsClosed() {
    runner
        .withPropertyValues("app.platform.export.approval.rules-version=")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .hasStackTraceContaining("审批规则版本未配置：受理门失败关闭，禁止无版本受理");
        });
  }

  @Test
  void whitespaceRulesVersionFailsClosed() {
    runner
        .withPropertyValues("app.platform.export.approval.rules-version=   ")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void explicitRulesVersionBootsAndIsReadable() {
    runner
        .withPropertyValues("app.platform.export.approval.rules-version=policy-test-v1")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(
                  context.getBean(ExportApprovalAdmissionRules.class).config().rulesVersion())
              .isEqualTo("policy-test-v1");
        });
  }
}
