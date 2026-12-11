package com.gmweb.service;

import javax.sql.DataSource;

public interface JdbcDialect {
  String databaseType();
  void validateConnection(DataSource dataSource) throws Exception;
}
