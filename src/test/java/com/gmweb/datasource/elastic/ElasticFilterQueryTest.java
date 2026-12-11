package com.gmweb.datasource.elastic;

import co.elastic.clients.elasticsearch.indices.GetMappingResponse;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.datasource.NestedConditionScopes;
import com.gmweb.datasource.RelativeTime;
import java.io.StringReader;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ElasticFilterQueryTest {
  @Test
  void correlatesConditionsUnderTheSameNestedPathAtEachDepth() throws Exception {
    var mapping = mapping("""
        {"first":{"mappings":{"properties":{
          "id":{"type":"long"}, "events":{"type":"nested","properties":{
            "actor":{"type":"keyword"}, "score":{"type":"long"},
            "message":{"type":"text","fields":{"raw":{"type":"keyword"}}},
            "details":{"type":"nested","properties":{"tag":{"type":"keyword"}}}
          }}
        }}}}
        """);
    assertThat(QuerySafety.field(mapping.fields(), "events.message.raw").filterOnly()).isTrue();
    assertThat(QuerySafety.field(mapping.fields(), "events").filterOnly()).isFalse();
    var filters = List.of(new Filter("id", Operator.GTE, 1), new Filter("events.actor", Operator.EQ, "Ada"),
        new Filter("events.score", Operator.GT, 30), new Filter("events.details.tag", Operator.IS_NULL, null));
    QuerySafety.validate(request(List.of("id"), filters), mapping.fields());
    var json = new ObjectMapper().valueToTree(ElasticFilterQuery.compile(filters, mapping.fields(), mapping));
    var root = json.at("/bool/filter");
    assertThat(root.size()).isEqualTo(2);
    var events = root.get(1).get("nested");
    assertThat(events.get("path").asText()).isEqualTo("events");
    var children = events.at("/query/bool/filter");
    assertThat(children.size()).isEqualTo(3);
    assertThat(children.get(0).at("/term/events.actor").asText()).isEqualTo("Ada");
    assertThat(children.get(1).at("/range/events.score/gt").asInt()).isEqualTo(30);
    assertThat(children.get(2).at("/nested/path").asText()).isEqualTo("events.details");
    assertThat(children.get(2).at("/nested/query/bool/filter/0/bool/must_not/exists/field").asText())
        .isEqualTo("events.details.tag");
    assertThatThrownBy(() -> QuerySafety.validate(request(List.of("events.actor"), List.of()), mapping.fields()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsMixedMappingsAndDoesNotAllowMissingRangeFieldsInAnAlias() {
    var mapping = mapping("""
        {"first":{"mappings":{"properties":{"id":{"type":"long"},"tenant":{"type":"keyword"},
          "events":{"type":"nested","properties":{"actor":{"type":"keyword"}}}}}},
        "second":{"mappings":{"properties":{"id":{"type":"long"},
          "events":{"type":"object","properties":{"actor":{"type":"keyword"}}}}}}}
        """);
    assertThat(mapping.fields()).extracting(Field::name).contains("id", "tenant").doesNotContain("events", "events.actor");
    var filter = new Filter("tenant", Operator.IS_NULL, null).requiring(Filter.Requirement.ENFORCED_ROOT);
    assertThatThrownBy(() -> ElasticFilterQuery.compile(List.of(filter), mapping.fields(), mapping))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void compilesOneDateBucketRangeAndRetainsExactAndMissingGroupPredicates() {
    var mapping = mapping("""
        {"first":{"mappings":{"properties":{
          "timestamp":{"type":"date_nanos","format":"epoch_millis"},
          "level":{"type":"long"},"category":{"type":"keyword"}
        }}}}
        """);
    var start = Instant.parse("2026-03-08T05:00:00Z");
    var end = Instant.parse("2026-03-09T04:00:00Z");
    var filters = List.of(new Filter("timestamp", Operator.GTE, start.toString())
        .withTimeBounds(new RelativeTime.Bounds(start, end)), new Filter("level", Operator.EQ, "9007199254740993"),
        new Filter("category", Operator.IS_NULL, null));
    QuerySafety.validate(request(List.of("category"), filters), mapping.fields());
    var tree = new ObjectMapper().valueToTree(ElasticFilterQuery.compile(filters, mapping.fields(), mapping));
    assertThat(tree.at("/bool/filter").size()).isEqualTo(3);
    assertThat(tree.at("/bool/filter/0/range/timestamp").size()).isEqualTo(3);
    assertThat(tree.at("/bool/filter/0/range/timestamp/gte").asText()).isEqualTo(start.toString());
    assertThat(tree.at("/bool/filter/0/range/timestamp/lt").asText()).isEqualTo(end.toString());
    assertThat(tree.at("/bool/filter/0/range/timestamp/format").asText()).isEqualTo("strict_date_optional_time_nanos");
    assertThat(tree.at("/bool/filter/1/term/level").asLong()).isEqualTo(9007199254740993L);
    assertThat(tree.at("/bool/filter/2/bool/must_not/exists/field").asText()).isEqualTo("category");
  }

  @Test
  void keepsThePhysicalFilterRequirementOutsideTheJsonContract() throws Exception {
    var json = new ObjectMapper();
    var raw = """
        {"field":"events.actor","operator":"EQ","value":"Ada","requirement":"ENFORCED_ROOT"}
        """;
    Filter filter = json.readValue(raw, Filter.class);
    assertThat(filter.requirement()).isEqualTo(Filter.Requirement.ANY);
    assertThat(json.valueToTree(filter.requiring(Filter.Requirement.FILTER_ONLY)).has("requirement")).isFalse();
  }

  @Test void appliesMixedBooleanGroupsInsideEachNestedElement() {
    var mapping = groupsMapping();
    var actor = new Filter("events.actor", Operator.EQ, "Ada");
    var tag = new Filter("events.details.tag", Operator.EQ, "rare");
    var weight = new Filter("events.details.weight", Operator.GTE, 7);
    var detail = new ConditionGroup(ConditionGroup.Logic.NESTED_AND, List.of(tag, weight), List.of(), tag.field());
    var withinEvent = new ConditionGroup(ConditionGroup.Logic.OR,
        List.of(new Filter("events.score", Operator.GTE, 40)), List.of(detail));
    var event = new ConditionGroup(ConditionGroup.Logic.NESTED_AND, List.of(actor), List.of(withinEvent), actor.field());
    var root = new ConditionGroup(ConditionGroup.Logic.OR, List.of(new Filter("status", Operator.EQ, "exception")), List.of(event));
    var enforced = List.of(new Filter("status", Operator.NE, "hidden").requiring(Filter.Requirement.ENFORCED_ROOT));
    QuerySafety.validate(new ReadRequest("", "players", List.of("id"), enforced, List.of(), 20,
        null, null, null, null, root), mapping.fields());
    var pinned = NestedConditionScopes.pin(root, mapping::nestedPaths);
    var query = new ObjectMapper().valueToTree(ElasticFilterQuery.compile(enforced, pinned, mapping.fields(), mapping));
    var alternatives = query.at("/bool/filter/1/bool/should");
    assertThat(alternatives.get(0).at("/term/status").asText()).isEqualTo("exception");
    var element = alternatives.get(1).path("nested");
    assertThat(element.path("path").asText()).isEqualTo("events");
    assertThat(element.at("/query/bool/filter/0/term/events.actor").asText()).isEqualTo("Ada");
    var choice = element.at("/query/bool/filter/1/bool/should");
    assertThat(choice.get(0).at("/range/events.score/gte").asInt()).isEqualTo(40);
    assertThat(choice.get(1).at("/nested/path").asText()).isEqualTo("events.details");
    assertThat(choice.get(1).at("/nested/query/bool/filter").size()).isEqualTo(2);
  }

  @Test void refusesCrossArrayGroupsAndChangesInTheRegisteredAncestor() {
    var mapping = groupsMapping();
    var actor = new Filter("events.actor", Operator.EQ, "Ada");
    var other = new Filter("labels.value", Operator.EQ, "rare");
    var invalid = new ConditionGroup(ConditionGroup.Logic.NESTED_OR, List.of(actor, other), List.of(), actor.field());
    assertThatIllegalArgumentException().isThrownBy(() -> NestedConditionScopes.pin(invalid, mapping::nestedPaths));
    var grouped = new ConditionGroup(ConditionGroup.Logic.NESTED_AND, List.of(actor), List.of(), actor.field());
    var pinned = NestedConditionScopes.pin(grouped, mapping::nestedPaths);
    assertThatIllegalArgumentException().isThrownBy(() ->
        NestedConditionScopes.scope(pinned, unused -> List.of("events", "events.actor"), List.of()));
  }

  private static ElasticFieldMapping groupsMapping() {
    return mapping("""
        {"first":{"mappings":{"properties":{
          "id":{"type":"long"}, "status":{"type":"keyword"},
          "events":{"type":"nested","properties":{
            "actor":{"type":"keyword"}, "score":{"type":"long"},
            "details":{"type":"nested","properties":{"tag":{"type":"keyword"},"weight":{"type":"long"}}}
          }}, "labels":{"type":"nested","properties":{"value":{"type":"keyword"}}}
        }}}}
        """);
  }

  private static ReadRequest request(List<String> fields, List<Filter> filters) {
    return new ReadRequest("", "players", fields, filters, List.of(), 20);
  }

  private static ElasticFieldMapping mapping(String json) {
    var mapper = new JacksonJsonpMapper();
    try (var parser = mapper.jsonProvider().createParser(new StringReader(json))) {
      return new ElasticFieldMapping(GetMappingResponse._DESERIALIZER.deserialize(parser, mapper));
    }
  }
}
