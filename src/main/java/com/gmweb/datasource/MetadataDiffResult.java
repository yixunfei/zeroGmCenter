package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.routing.RoutingContract.FieldMapping;
import java.util.*;

/**
 * On-demand comparison between what dataset bindings expect from a connection and what the live
 * source currently exposes. Pure logic only: no Spring, no I/O, fully unit-testable.
 */
public final class MetadataDiffResult {
  private MetadataDiffResult() {}

  public record FieldDiff(String kind, String logical, String physical, String expectedType, String actualType) {}
  public record BindingDiff(long bindingId, String bindingName, String datasetName, String namespace, String object,
      String status, String message, List<FieldDiff> differences) {}
  public record View(List<BindingDiff> bindings) {
    public static View empty() { return new View(List.of()); }
  }

  /** Field-difference kinds ordered by severity: a missing column breaks reads, a new source column is informational. */
  public static final String MISSING_IN_SOURCE = "MISSING_IN_SOURCE";
  public static final String TYPE_CHANGED = "TYPE_CHANGED";
  public static final String FIELD_USAGE_CHANGED = "FIELD_USAGE_CHANGED";
  public static final String UNMAPPED_SOURCE_FIELD = "UNMAPPED_SOURCE_FIELD";
  public static final String OK = "OK";
  public static final String DRIFTED = "DRIFTED";
  public static final String SOURCE_UNAVAILABLE = "SOURCE_UNAVAILABLE";

  /**
   * Compares one binding's expectations (dataset logical fields + logical-to-physical mapping +
   * referenced physical columns) against the live source fields.
   */
  public static BindingDiff diff(long bindingId, String bindingName, String datasetName, String namespace, String object,
      List<Field> datasetFields, List<FieldMapping> mapping, Collection<String> referencedColumns, List<Field> liveFields) {
    Map<String, Field> live = new LinkedHashMap<>();
    for (Field field : liveFields) live.put(field.name(), field);
    Map<String, Field> logical = new LinkedHashMap<>();
    for (Field field : datasetFields) logical.put(field.name(), field);
    List<FieldDiff> differences = new ArrayList<>();
    for (FieldMapping entry : mapping) {
      Field target = logical.get(entry.logical());
      Field source = live.get(entry.physical());
      if (source == null) {
        differences.add(new FieldDiff(MISSING_IN_SOURCE, entry.logical(), entry.physical(),
            target == null ? null : target.type().name(), null));
      } else if (target != null && target.type() != source.type()) {
        differences.add(new FieldDiff(TYPE_CHANGED, entry.logical(), entry.physical(),
            target.type().name(), source.type().name()));
      } else if (target != null && target.filterOnly() != source.filterOnly()) {
        differences.add(new FieldDiff(FIELD_USAGE_CHANGED, entry.logical(), entry.physical(),
            target.type().name(), source.type().name()));
      }
    }
    Set<String> referenced = new HashSet<>(referencedColumns);
    for (FieldMapping entry : mapping) referenced.add(entry.physical());
    for (Field field : liveFields)
      if (!referenced.contains(field.name()))
        differences.add(new FieldDiff(UNMAPPED_SOURCE_FIELD, null, field.name(), null, field.type().name()));
    boolean drifted = differences.stream().anyMatch(difference -> !UNMAPPED_SOURCE_FIELD.equals(difference.kind()));
    String status = drifted ? DRIFTED : OK;
    String message = drifted ? "绑定引用的字段与当前源不一致，相关查询可能失败" : null;
    return new BindingDiff(bindingId, bindingName, datasetName, namespace, object, status, message,
        differences.isEmpty() ? List.of() : List.copyOf(differences));
  }
}
