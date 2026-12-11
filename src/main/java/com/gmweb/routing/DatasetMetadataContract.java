package com.gmweb.routing;

import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataContract.ValueType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;

final class DatasetMetadataContract {
  private DatasetMetadataContract() {}

  record FieldNote(@Size(max = 80) String label, @Size(max = 300) String description) {}
  record Documentation(@Size(max = 700) String description,
      @Size(max = 100) Map<@NotBlank @Size(max = 100) String, @NotNull @Valid FieldNote> fields) {
    Documentation {
      fields = fields == null ? Map.of() : fields;
    }
  }
  record Update(@NotNull @Min(0) Long version, @NotNull @Valid Documentation documentation) {}
  record EditView(long version, Documentation documentation) {}
  record FieldView(String name, ValueType type, String nativeType, boolean nullable, String label, String description,
      boolean selectable, boolean masked, boolean filterable, boolean sortable, boolean groupable,
      boolean exportable) {}
  record ReadView(String description, ConnectorType sourceType, boolean aggregate, boolean exactDistinct,
      List<FieldView> fields) {}
}
