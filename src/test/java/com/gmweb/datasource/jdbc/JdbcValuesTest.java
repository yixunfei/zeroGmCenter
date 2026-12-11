package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * H04-MYSQL-NUMERIC-READ / C-3：连接器侧数值规范化规则。
 * 仅 MySQL 且列 nativeType 以 DECIMAL( 开头的 BigDecimal 值用 toPlainString；
 * 其余（非 MySQL、nativeType=null 的 FLOAT/REAL/DOUBLE 通道、BigInteger、Long）保持
 * ResultCollector 现有通道。不能按 ValueType.DECIMAL 判断：FLOAT/REAL/DOUBLE 映射同一枚举。
 */
class JdbcValuesTest {
  static final Field DEC7 = new Field("amount", ValueType.DECIMAL, "DECIMAL(12,7)", true);
  static final Field FLOAT_LIKE = new Field("ratio", ValueType.DECIMAL, null, true);
  static final Field BIG_UNSIGNED = new Field("views", ValueType.INTEGER, "BIGINT UNSIGNED", true);
  static final Field SIGNED_BIG = new Field("count", ValueType.INTEGER, null, true);

  @Test void mysqlDecimalScaleSevenKeepsPlainScaleText() {
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, new BigDecimal("0.0000001"), DEC7))
        .isEqualTo("0.0000001"); // BigDecimal.toString() would be 1E-7
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, new BigDecimal("0E-7"), DEC7))
        .isEqualTo("0.0000000"); // toString() would be 0E-7
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, new BigDecimal("-0.300000"), DEC7))
        .isEqualTo("-0.300000");
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, new BigDecimal("42.500000"), DEC7))
        .isEqualTo("42.500000");
  }

  @Test void nullNativeTypeOrOtherConnectorKeepsTheLegacyChannel() {
    // FLOAT/REAL/DOUBLE map to the same ValueType.DECIMAL with nativeType null.
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, new BigDecimal("0.0000001"), FLOAT_LIKE))
        .isEqualTo("1E-7"); // legacy ResultCollector behavior stays untouched
    assertThat(JdbcValues.normalize(ConnectorType.TIMESCALEDB, new BigDecimal("0.0000001"), DEC7))
        .isEqualTo("1E-7");
    assertThat(JdbcValues.normalize(ConnectorType.CLICKHOUSE, new BigDecimal("0.0000001"), DEC7))
        .isEqualTo("1E-7");
    // A non-decimal nativeType never triggers plain-string conversion.
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, new BigDecimal("0.0000001"), BIG_UNSIGNED))
        .isEqualTo("1E-7");
  }

  @Test void bigIntegersAndSignedLongsKeepTheirExistingRepresentation() {
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, new BigInteger("18446744073709551615"), BIG_UNSIGNED))
        .isEqualTo("18446744073709551615");
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, new BigInteger("18446744073709551615"), DEC7))
        .isEqualTo("18446744073709551615");
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, 9007199254740991L, SIGNED_BIG))
        .isEqualTo(9007199254740991L); // JSON number inside the signed safe range
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, -9007199254740992L, SIGNED_BIG))
        .isEqualTo("-9007199254740992"); // outside the safe range becomes a string
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, Long.MIN_VALUE, SIGNED_BIG))
        .isEqualTo("-9223372036854775808");
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, null, DEC7)).isNull();
    assertThat(JdbcValues.normalize(ConnectorType.MYSQL, "text", DEC7)).isEqualTo("text");
  }

  @Test void clickHouseKeepsTheOffsetOfEachTimestampInAnOverlappingHour() throws Exception {
    var rows = mock(ResultSet.class);
    Field stamp = new Field("stamp", ValueType.DATETIME, true);
    when(rows.getObject("stamp", OffsetDateTime.class)).thenReturn(
        OffsetDateTime.parse("2026-11-01T01:30:00.123456-04:00"),
        OffsetDateTime.parse("2026-11-01T01:30:00.123456-05:00"), null);
    assertThat(JdbcValues.read(rows, ConnectorType.CLICKHOUSE, stamp)).isEqualTo("2026-11-01T05:30:00.123456Z");
    assertThat(JdbcValues.read(rows, ConnectorType.CLICKHOUSE, stamp)).isEqualTo("2026-11-01T06:30:00.123456Z");
    assertThat(JdbcValues.read(rows, ConnectorType.CLICKHOUSE, stamp)).isNull();
  }
}
