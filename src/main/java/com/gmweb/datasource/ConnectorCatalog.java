package com.gmweb.datasource;

import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class ConnectorCatalog {
  private final Map<ConnectorType, DataConnector> connectors = new EnumMap<>(ConnectorType.class);
  public ConnectorCatalog(List<DataConnector> registrations) {
    for (DataConnector connector : registrations) {
      if (connectors.put(connector.type(), connector) != null)
        throw new IllegalStateException("Duplicate data connector: " + connector.type());
    }
  }
  public DataConnector require(ConnectorType type) {
    DataConnector connector = connectors.get(type);
    if (connector == null) throw new IllegalArgumentException("该连接器未安装");
    return connector;
  }
  public List<DataContract.Capability> capabilities() {
    return connectors.values().stream().map(DataConnector::capability).toList();
  }
}
