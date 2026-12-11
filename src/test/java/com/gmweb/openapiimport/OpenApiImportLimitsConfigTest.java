package com.gmweb.openapiimport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * N3 配置边界接线：openapi.import.max-bytes 允许 64KiB–8MiB（含最小/默认/最大），
 * 越界值在启动接线处拒绝（fail fast），核心安全默认不变。
 */
class OpenApiImportLimitsConfigTest {

  private final OpenApiImportLimitsConfig config = new OpenApiImportLimitsConfig();

  @Test
  void acceptsMinimumDefaultAndMaximum() {
    assertThat(config.openApiParseLimits(64 * 1024).maxBytes()).isEqualTo(64 * 1024);
    assertThat(config.openApiParseLimits(OpenApiParseLimits.DEFAULT_MAX_BYTES).maxBytes())
        .isEqualTo(2 * 1024 * 1024);
    assertThat(config.openApiParseLimits(8 * 1024 * 1024).maxBytes()).isEqualTo(8 * 1024 * 1024);
  }

  @Test
  void rejectsOutOfRangeConfiguration() {
    assertThatThrownBy(() -> config.openApiParseLimits(64 * 1024 - 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> config.openApiParseLimits(8 * 1024 * 1024 + 1))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
