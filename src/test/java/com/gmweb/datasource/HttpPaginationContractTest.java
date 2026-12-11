package com.gmweb.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.HttpPagination;
import org.junit.jupiter.api.Test;

/** Fail-closed structural validation of the registered pagination contract. */
class HttpPaginationContractTest {
  private static HttpPagination valid() {
    return new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 600000);
  }

  @Test
  void acceptsAValidContractAndNormalizesAnEmptyPageEcho() {
    HttpPagination contract = valid();
    assertThat(contract.pageSize()).isEqualTo(100);
    assertThat(contract.pageEchoField()).isEqualTo("data.page");
    assertThat(new HttpPagination("items", "has_next", " ", "page", "page_size", 1, 1, 1, 1024, 1000).pageEchoField()).isNull();
  }

  @Test
  void rejectsFieldPathsOutsideTheRegisteredCharacterSet() {
    assertThatThrownBy(() -> new HttpPagination("data.it em", "has_next", null, "page", "page_size", 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("点路径");
    assertThatThrownBy(() -> new HttpPagination("items", "has..next", null, "page", "page_size", 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new HttpPagination("items", "has_next", null, "page size", "page_size", 100, 10000, 1, 1024, 1000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("参数名");
  }

  @Test
  void rejectsBudgetsAndPageSizesOutsideTheRegisteredBounds() {
    assertThatCode(HttpPaginationContractTest::valid).doesNotThrowAnyException();
    assertThatThrownBy(() -> page(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> page(1001)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> requests(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> requests(100001)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> rows(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> bytes(1023)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> duration(999)).isInstanceOf(IllegalArgumentException.class);
  }

  private static HttpPagination page(int pageSize) {
    return new HttpPagination("items", "has_next", null, "page", "page_size", pageSize, 10000, 1000000, 100000000, 600000);
  }

  private static HttpPagination requests(long maxRequests) {
    return new HttpPagination("items", "has_next", null, "page", "page_size", 100, maxRequests, 1000000, 100000000, 600000);
  }

  private static HttpPagination rows(long maxRows) {
    return new HttpPagination("items", "has_next", null, "page", "page_size", 100, 10000, maxRows, 100000000, 600000);
  }

  private static HttpPagination bytes(long maxBytes) {
    return new HttpPagination("items", "has_next", null, "page", "page_size", 100, 10000, 1000000, maxBytes, 600000);
  }

  private static HttpPagination duration(long maxDurationMs) {
    return new HttpPagination("items", "has_next", null, "page", "page_size", 100, 10000, 1000000, 100000000, maxDurationMs);
  }
}
