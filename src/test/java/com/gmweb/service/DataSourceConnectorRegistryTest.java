package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class DataSourceConnectorRegistryTest {
  @Test
  void exposesAccurateCapabilitiesAndExplicitUnavailableConnectors() {
    DataSourceConnectorRegistry registry = new DataSourceConnectorRegistry(new JdbcDialectRegistry());
    assertThat(registry.require("mysql").available()).isTrue();
    assertThat(registry.require("TIDB").status()).isEqualTo("COMPATIBLE");
    assertThat(registry.require("TIMESCALEDB").protocol()).isEqualTo("JDBC_POSTGRESQL");
    for (String type : List.of("MONGODB", "CLICKHOUSE", "ELASTICSEARCH", "HIVE")) {
      var capability = registry.require(type);
      assertThat(capability.available()).isFalse();
      if ("HIVE".equals(type)) assertThat(capability.reason()).contains("未安装");
      else assertThat(capability.reason()).contains("数据平台连接器");
    }
    assertThat(registry.list()).hasSize(10);
  }
}
