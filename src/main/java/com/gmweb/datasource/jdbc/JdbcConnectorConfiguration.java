package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.ConnectorType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class JdbcConnectorConfiguration {
  @Bean JdbcConnector mysqlDataConnector() { return new JdbcConnector(ConnectorType.MYSQL); }
  @Bean JdbcConnector timescaleDataConnector() { return new JdbcConnector(ConnectorType.TIMESCALEDB); }
  @Bean JdbcConnector clickhouseDataConnector() { return new JdbcConnector(ConnectorType.CLICKHOUSE); }
}
