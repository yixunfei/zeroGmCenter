package com.gmweb.routing;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class RoutingJson {
  private final ObjectMapper mapper;
  public RoutingJson(ObjectMapper mapper) { this.mapper = mapper; }
  public String write(Object value) {
    try { return mapper.writeValueAsString(value); }
    catch (Exception e) { throw new IllegalArgumentException("配置格式无效"); }
  }
  public <T> T read(String json, Class<T> type) {
    try { return mapper.readValue(json, type); }
    catch (Exception e) { throw new IllegalStateException("保存的配置无法读取，请重新配置"); }
  }
  public List<Field> fields(String json) {
    try { return mapper.readValue(json, new TypeReference<>() {}); }
    catch (Exception e) { throw new IllegalStateException("数据集字段无法读取"); }
  }
}
