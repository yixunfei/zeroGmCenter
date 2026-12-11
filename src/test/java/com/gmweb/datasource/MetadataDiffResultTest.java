package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.MetadataDiffResult.BindingDiff;
import com.gmweb.datasource.MetadataDiffResult.FieldDiff;
import com.gmweb.routing.RoutingContract.FieldMapping;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** Pure diff logic: no Spring, no I/O — every difference kind and the OK case. */
class MetadataDiffResultTest {
  private final List<Field> datasetFields = List.of(
      new Field("player_name", ValueType.STRING, true),
      new Field("balance", ValueType.DECIMAL, true));
  private final List<FieldMapping> mapping = List.of(
      new FieldMapping("player_name", "name"),
      new FieldMapping("balance", "balance"));

  @Test void reportsMissingPhysicalColumnsAsBreakingDrift() {
    BindingDiff diff = MetadataDiffResult.diff(1, "绑定", "玩家目录", "", "players", datasetFields, mapping, List.of(),
        List.of(new Field("name", ValueType.STRING, true))); // balance disappeared from the source
    assertThat(diff.status()).isEqualTo(MetadataDiffResult.DRIFTED);
    assertThat(diff.differences()).containsExactly(
        new FieldDiff(MetadataDiffResult.MISSING_IN_SOURCE, "balance", "balance", "DECIMAL", null));
    assertThat(diff.message()).contains("不一致");
  }

  @Test void reportsTypeChangesWithBothTypes() {
    BindingDiff diff = MetadataDiffResult.diff(1, "绑定", "玩家目录", "", "players", datasetFields, mapping, List.of(),
        List.of(new Field("name", ValueType.STRING, true), new Field("balance", ValueType.STRING, true)));
    assertThat(diff.status()).isEqualTo(MetadataDiffResult.DRIFTED);
    assertThat(diff.differences()).containsExactly(
        new FieldDiff(MetadataDiffResult.TYPE_CHANGED, "balance", "balance", "DECIMAL", "STRING"));
  }

  @Test void reportsUnmappedSourceFieldsWithoutMarkingTheBindingDrifted() {
    BindingDiff diff = MetadataDiffResult.diff(1, "绑定", "玩家目录", "", "players", datasetFields, mapping, List.of(),
        List.of(new Field("name", ValueType.STRING, true), new Field("balance", ValueType.DECIMAL, true),
            new Field("extra", ValueType.INTEGER, true)));
    assertThat(diff.status()).isEqualTo(MetadataDiffResult.OK);
    assertThat(diff.differences()).containsExactly(
        new FieldDiff(MetadataDiffResult.UNMAPPED_SOURCE_FIELD, null, "extra", null, "INTEGER"));
  }

  @Test void scopeAndFilterColumnsAreReferencedAndNeverReportedAsUnmapped() {
    BindingDiff diff = MetadataDiffResult.diff(1, "绑定", "玩家目录", "", "players", datasetFields, mapping,
        List.of("game_key"), // referenced by a scope column, not by the mapping
        List.of(new Field("name", ValueType.STRING, true), new Field("balance", ValueType.DECIMAL, true),
            new Field("game_key", ValueType.STRING, true)));
    assertThat(diff.status()).isEqualTo(MetadataDiffResult.OK);
    assertThat(diff.differences()).isEmpty();
  }

  @Test void identicalShapeIsOkWithNoDifferences() {
    BindingDiff diff = MetadataDiffResult.diff(1, "绑定", "玩家目录", "", "players", datasetFields, mapping, List.of(),
        List.of(new Field("name", ValueType.STRING, true), new Field("balance", ValueType.DECIMAL, true)));
    assertThat(diff.status()).isEqualTo(MetadataDiffResult.OK);
    assertThat(diff.differences()).isEmpty();
    assertThat(diff.message()).isNull();
  }
}
