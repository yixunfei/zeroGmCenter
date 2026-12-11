package com.gmweb.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.HttpCursorPagination;
import org.junit.jupiter.api.Test;

/**
 * Fail-closed structural validation of the registered cursor pagination contract
 * (H03-HTTP-CURSOR-IMPLEMENTATION R1): every bound mirrors the accepted page/offset contracts —
 * same dot paths, same tokens, same budget domains — plus the required next-cursor field and the
 * opaque-token validation used at the execution boundary.
 */
class HttpCursorPaginationContractTest {
  private static HttpCursorPagination valid() {
    return new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
        100, 10000, 1000000, 100000000, 600000);
  }

  @Test
  void acceptsAValidContractAndNormalizesABlankPageSizeParam() {
    HttpCursorPagination contract = valid();
    assertThat(contract.pageSize()).isEqualTo(100);
    assertThat(contract.nextCursorField()).isEqualTo("data.next_cursor");
    assertThat(contract.pageSizeParam()).isNull();
    assertThat(new HttpCursorPagination("items", "has_next", "next", "cursor", " ", 1, 1, 1, 1024, 1000)
        .pageSizeParam()).isNull();
    assertThat(new HttpCursorPagination("items", "has_next", "next", "cursor", "limit", 1, 1, 1, 1024, 1000)
        .pageSizeParam()).isEqualTo("limit");
  }

  @Test
  void rejectsFieldPathsOutsideTheRegisteredCharacterSet() {
    assertThatThrownBy(() -> new HttpCursorPagination("data.it em", "has_next", "next", "cursor", null, 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("点路径");
    assertThatThrownBy(() -> new HttpCursorPagination("items", "has..next", "next", "cursor", null, 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new HttpCursorPagination("items", "has_next", "next cursor", "cursor", null, 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("下一页游标字段");
    assertThatThrownBy(() -> new HttpCursorPagination("items", "has_next", "next", "cursor value", null, 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("参数名");
    assertThatThrownBy(() -> new HttpCursorPagination("items", "has_next", "next", "cursor", "size value", 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("页大小参数名");
  }

  @Test
  void rejectsBudgetsAndPageSizesOutsideTheRegisteredBounds() {
    assertThatCode(HttpCursorPaginationContractTest::valid).doesNotThrowAnyException();
    assertThatThrownBy(() -> pageSize(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> pageSize(1001)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> requests(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> requests(100001)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> rows(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> rows(10000001)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> bytes(1023)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> bytes(1000000001L)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> duration(999)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> duration(3600001)).isInstanceOf(IllegalArgumentException.class);
  }

  /** The opaque-token validation: length, charset and blank/trailing-space shapes. */
  @Test
  void validatesServerSuppliedCursorTokensFailClosed() {
    HttpCursorPagination contract = valid();
    assertThat(contract.isValidCursor("cur-1")).isTrue();
    assertThat(contract.isValidCursor("a".repeat(512))).isTrue(); // the cap itself is legal
    assertThatThrownBy(() -> contract.requireValidCursor("a".repeat(513)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("游标为空或包含不支持的字符");
    assertThat(contract.isValidCursor(null)).isFalse();
    assertThat(contract.isValidCursor("")).isFalse();
    assertThat(contract.isValidCursor("   ")).isFalse();
    assertThat(contract.isValidCursor(" cur-1")).isFalse(); // trailing/leading spaces never travel
    assertThat(contract.isValidCursor("cur-1 ")).isFalse();
    assertThat(contract.isValidCursor("cur/1")).isFalse();
    assertThat(contract.isValidCursor("cur?x")).isFalse();
    assertThat(contract.isValidCursor("cur#x")).isFalse();
    assertThat(contract.isValidCursor("cur%41")).isFalse();
    assertThat(contract.isValidCursor("cur&x")).isFalse();
    assertThat(contract.isValidCursor("cur=x")).isFalse();
    assertThat(contract.isValidCursor("http://127.0.0.1:1/steal")).isFalse(); // a next URL is never a token
  }

  private static HttpCursorPagination pageSize(int pageSize) {
    return new HttpCursorPagination("items", "has_next", "next", "cursor", null, pageSize, 10000, 1000000, 100000000, 600000);
  }

  private static HttpCursorPagination requests(long maxRequests) {
    return new HttpCursorPagination("items", "has_next", "next", "cursor", null, 100, maxRequests, 1000000, 100000000, 600000);
  }

  private static HttpCursorPagination rows(long maxRows) {
    return new HttpCursorPagination("items", "has_next", "next", "cursor", null, 100, 10000, maxRows, 100000000, 600000);
  }

  private static HttpCursorPagination bytes(long maxBytes) {
    return new HttpCursorPagination("items", "has_next", "next", "cursor", null, 100, 10000, 1000000, maxBytes, 600000);
  }

  private static HttpCursorPagination duration(long maxDurationMs) {
    return new HttpCursorPagination("items", "has_next", "next", "cursor", null, 100, 10000, 1000000, 100000000, maxDurationMs);
  }
}
