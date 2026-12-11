package com.gmweb.queryexecution.approval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * P-3 唯一解析规则的边界（R3 §5.1）：HTTP 门禁与裁决内核共用本类。
 *
 * <p>trim 后 parseLong；空白/缺失不可用，解析失败/溢出不可用，0/负数不可用，正数可用。
 * 不设置默认 TTL，不把原值写入结果。
 */
class ApprovedTtlPolicyTest {

  static Stream<Arguments> cases() {
    return Stream.of(
        Arguments.of(null, ApprovedTtlPolicy.Reason.NOT_CONFIGURED, null),
        Arguments.of("", ApprovedTtlPolicy.Reason.NOT_CONFIGURED, null),
        Arguments.of("   ", ApprovedTtlPolicy.Reason.NOT_CONFIGURED, null),
        Arguments.of("abc", ApprovedTtlPolicy.Reason.INVALID, null),
        Arguments.of("1.5", ApprovedTtlPolicy.Reason.INVALID, null),
        Arguments.of("9223372036854775808", ApprovedTtlPolicy.Reason.INVALID, null),
        Arguments.of("0", ApprovedTtlPolicy.Reason.NON_POSITIVE, null),
        Arguments.of("-1", ApprovedTtlPolicy.Reason.NON_POSITIVE, null),
        Arguments.of("3600", null, 3600L),
        Arguments.of(" 3600 ", null, 3600L));
  }

  @ParameterizedTest(name = "[{index}] raw={0}")
  @MethodSource("cases")
  void parsesExactlyLikeDecisionKernel(
      String raw, ApprovedTtlPolicy.Reason expectedReason, Long expectedSeconds) {
    ApprovedTtlPolicy.Result result = ApprovedTtlPolicy.parse(raw);
    if (expectedReason != null) {
      assertThat(result).isInstanceOf(ApprovedTtlPolicy.Unavailable.class);
      ApprovedTtlPolicy.Unavailable unavailable = (ApprovedTtlPolicy.Unavailable) result;
      assertThat(unavailable.reason()).isEqualTo(expectedReason);
      if (raw != null && !raw.isBlank())
        assertThat(unavailable.message()).doesNotContain(raw);
    } else {
      assertThat(result).isInstanceOf(ApprovedTtlPolicy.Configured.class);
      assertThat(((ApprovedTtlPolicy.Configured) result).seconds()).isEqualTo(expectedSeconds);
    }
  }
}
