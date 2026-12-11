package com.gmweb.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.HttpOffsetPagination;
import org.junit.jupiter.api.Test;

/**
 * Fail-closed structural validation of the registered offset/limit pagination contract
 * (H03-HTTP-OFFSET-DESIGN-D05 §4.1): every bound mirrors the accepted page contract — same dot
 * paths, same tokens, same budget domains — plus the offset-specific echo field.
 */
class HttpOffsetPaginationContractTest {
  private static HttpOffsetPagination valid() {
    return new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 100000000, 600000);
  }

  @Test
  void acceptsAValidContractAndNormalizesAnEmptyOffsetEcho() {
    HttpOffsetPagination contract = valid();
    assertThat(contract.limit()).isEqualTo(100);
    assertThat(contract.offsetEchoField()).isEqualTo("data.offset");
    assertThat(new HttpOffsetPagination("items", "has_next", " ", "offset", "limit", 1, 1, 1, 1024, 1000).offsetEchoField()).isNull();
  }

  @Test
  void rejectsFieldPathsOutsideTheRegisteredCharacterSet() {
    assertThatThrownBy(() -> new HttpOffsetPagination("data.it em", "has_next", null, "offset", "limit", 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("点路径");
    assertThatThrownBy(() -> new HttpOffsetPagination("items", "has..next", null, "offset", "limit", 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new HttpOffsetPagination("items", "has_next", "data.off set", "offset", "limit", 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("offset 回显字段");
    assertThatThrownBy(() -> new HttpOffsetPagination("items", "has_next", null, "offset value", "limit", 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("参数名");
  }

  @Test
  void rejectsBudgetsAndWindowSizesOutsideTheRegisteredBounds() {
    assertThatCode(HttpOffsetPaginationContractTest::valid).doesNotThrowAnyException();
    assertThatThrownBy(() -> limit(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> limit(1001)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> requests(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> requests(100001)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> rows(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> rows(10000001)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> bytes(1023)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> bytes(1000000001L)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> duration(999)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> duration(3600001)).isInstanceOf(IllegalArgumentException.class);
  }

  private static HttpOffsetPagination limit(int limit) {
    return new HttpOffsetPagination("items", "has_next", null, "offset", "limit", limit, 10000, 1000000, 100000000, 600000);
  }

  private static HttpOffsetPagination requests(long maxRequests) {
    return new HttpOffsetPagination("items", "has_next", null, "offset", "limit", 100, maxRequests, 1000000, 100000000, 600000);
  }

  private static HttpOffsetPagination rows(long maxRows) {
    return new HttpOffsetPagination("items", "has_next", null, "offset", "limit", 100, 10000, maxRows, 100000000, 600000);
  }

  private static HttpOffsetPagination bytes(long maxBytes) {
    return new HttpOffsetPagination("items", "has_next", null, "offset", "limit", 100, 10000, 1000000, maxBytes, 600000);
  }

  private static HttpOffsetPagination duration(long maxDurationMs) {
    return new HttpOffsetPagination("items", "has_next", null, "offset", "limit", 100, 10000, 1000000, 100000000, maxDurationMs);
  }
}
