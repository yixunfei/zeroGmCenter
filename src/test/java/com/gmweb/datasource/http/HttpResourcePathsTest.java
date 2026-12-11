package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * H03-OPENAPI-PREVIEW-PATH-01 提取的共享资源路径规则最小行为测试（与既有
 * HttpResponses.validatedPath 同一实现，OpenAPI preview 模板替换后最终路径复用同一规则）：
 * 合法路径原样返回；null/非 / 开头/前导 //、..、反斜杠、%、?、#、空白全部拒绝。
 */
class HttpResourcePathsTest {

  @Test
  void validPathsAreReturnedUnchanged() {
    assertThat(HttpResourcePaths.requireValidPath("/players")).isEqualTo("/players");
    assertThat(HttpResourcePaths.requireValidPath("/players/42")).isEqualTo("/players/42");
    assertThat(HttpResourcePaths.requireValidPath("/p/x.y")).isEqualTo("/p/x.y");
  }

  @Test
  void forbiddenFormsAreRejected() {
    for (String bad : new String[] {null, "", "players", "//x", "/a..b", "/a\\b", "/a%20b",
        "/a?b", "/a#b", "/a b", "/a\nb", "/a\tb", "/a\nb\nc", "/a\r\nb"}) {
      String label = bad == null ? "null" : bad;
      assertThatThrownBy(() -> HttpResourcePaths.requireValidPath(bad))
          .as("path %s", label)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageNotContaining(label.isEmpty() ? "\u0000" : label); // 消息不含调用方输入
    }
  }
}
