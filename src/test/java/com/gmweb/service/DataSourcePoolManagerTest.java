package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.model.DataSource;
import org.junit.jupiter.api.Test;

class DataSourcePoolManagerTest {
  @Test
  void fingerprintIncludesTenantRelevantConfiguration() {
    DataSource source = new DataSource();
    source.setId(7L);
    source.setDatabaseType("H2");
    source.setDatabaseUrl("jdbc:h2:mem:pool-test");
    source.setDatabaseUsername("sa");
    source.setConfigJson("{\"query\":\"select 1\"}");
    String first = DataSourcePoolManager.DataSourceConfig.fingerprint(source);
    source.setConfigJson("{\"query\":\"select 2\"}");
    assertThat(DataSourcePoolManager.DataSourceConfig.fingerprint(source)).isNotEqualTo(first);
  }

  @Test
  void samePoolKeyIsStable() {
    DataSourcePoolManager.DataSourceConfig config = new DataSourcePoolManager.DataSourceConfig(
        1L, 7L, "H2", "jdbc:h2:mem:pool-test", "sa", "", "fingerprint");
    assertThat(config.poolKey()).isEqualTo(config.poolKey());
    assertThat(config.poolKey()).contains("1:7:H2");
  }
}
