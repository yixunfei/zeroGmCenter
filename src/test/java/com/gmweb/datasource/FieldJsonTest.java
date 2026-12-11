package com.gmweb.datasource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * H04-MYSQL-NUMERIC-READ / C-1：Field 的 nativeType 序列化契约。
 * null nativeType（现状通道）不输出该属性；非 null 输出字符串。既有 name/type/nullable 不变。
 */
class FieldJsonTest {
  static final ObjectMapper JSON = new ObjectMapper();

  @Test void nullNativeTypeIsOmittedAndLegacyKeysStay() throws Exception {
    Field field = new Field("amount", ValueType.DECIMAL, true); // three-arg convenience delegates
    assertThat(field.nativeType()).isNull();
    String text = JSON.writeValueAsString(field);
    assertThat(text).isEqualTo("{\"name\":\"amount\",\"type\":\"DECIMAL\",\"nullable\":true}");
    Field back = JSON.readValue(text, Field.class);
    assertThat(back).isEqualTo(new Field("amount", ValueType.DECIMAL, null, true));
  }

  @Test void nativeTypeIsSerializedAsString() throws Exception {
    Field field = new Field("amount", ValueType.DECIMAL, "DECIMAL(12,7)", true);
    assertThat(JSON.readTree(JSON.writeValueAsString(field)).path("nativeType").asText())
        .isEqualTo("DECIMAL(12,7)");
  }
}
