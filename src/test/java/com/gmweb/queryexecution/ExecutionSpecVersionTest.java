package com.gmweb.queryexecution;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.RelativeTime;
import com.gmweb.datasource.TimeBucket;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.queryexecution.approval.query.FrozenQueryView;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ExecutionSpecVersionTest {
  private final ObjectMapper json = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
  private final ExecutionStamp legacyStamp = new ExecutionStamp(1, 2, 3, 4, Map.of("dataset", 0L));
  private final Context context = new Context(null, null, null, null);

  private record PreviousSpec(long datasetId, PreviewRequest definition, ExecutionStamp stamp) {}

  @Test void existingRowsRemainReadableAndWritable() throws Exception {
    var definition = new PreviewRequest(context, List.of("name"), List.of(), List.of(), 20);
    var previous = new PreviousSpec(1, definition, legacyStamp);
    assertThat(json.readValue(json.writeValueAsBytes(previous), Spec.class)).isEqualTo(new Spec(1, definition, legacyStamp));
    assertThat(json.readValue(json.writeValueAsBytes(new Spec(1, definition, legacyStamp)), PreviousSpec.class)).isEqualTo(previous);
  }

  @Test void versionedSpecCannotBeMistakenForACompleteLegacyDefinition() throws Exception {
    var group = new ConditionGroup(ConditionGroup.Logic.OR, List.of(new Filter("name", Operator.EQ, "Ada")), List.of());
    var definition = new PreviewRequest(context, List.of("name"), List.of(), List.of(), 20, null, group);
    var stamp = legacyStamp.withQueryDefinitionVersion();
    assertThat(stamp.routingVersions()).isEqualTo(legacyStamp.versions());
    var spec = new Spec(1, definition, stamp);
    byte[] versioned = json.writeValueAsBytes(spec);
    assertThat(json.readValue(versioned, Spec.class)).isEqualTo(spec);
    assertThat(json.readValue(versioned, PreviousSpec.class).definition()).isNull();
    assertThatThrownBy(() -> json.readValue(json.writeValueAsBytes(new PreviousSpec(1, definition, stamp)), Spec.class))
        .isInstanceOf(com.fasterxml.jackson.databind.exc.ValueInstantiationException.class);
  }

  @Test void relativeSpecPersistsResolvedBoundsAndRedactsThemFromLimitedReviewers() throws Exception {
    ObjectMapper mapper = json.copy().findAndRegisterModules();
    var policy = new RelativeTime(RelativeTime.Mode.ROLLING, TimeBucket.Unit.HOUR, 1, "UTC");
    var relative = new Filter("created", Operator.IN_RELATIVE_TIME, null, Filter.Requirement.ANY, policy, null);
    var group = new ConditionGroup(ConditionGroup.Logic.OR, List.of(relative), List.of());
    var definition = new PreviewRequest(context, List.of("name"), List.of(), List.of(), 20, null, group);
    var stamp = legacyStamp.withQueryDefinitionVersion(DatasetQueryPlanner.RELATIVE_TIME_VERSION);
    var bounds = policy.resolve(Instant.parse("2026-11-01T13:00:00.123Z"));
    var spec = new Spec(1, definition, stamp, List.of(bounds));
    var wire = mapper.valueToTree(spec);
    assertThat(mapper.treeToValue(wire, Spec.class)).isEqualTo(spec);
    assertThat(wire.at("/relativeTimeBounds/0/endExclusive").asText()).isEqualTo("2026-11-01T13:00:00.123Z");
    ((com.fasterxml.jackson.databind.node.ObjectNode) wire).remove("relativeTimeBounds");
    assertThatThrownBy(() -> mapper.treeToValue(wire, Spec.class))
        .isInstanceOf(com.fasterxml.jackson.databind.exc.ValueInstantiationException.class);

    var visible = mapper.valueToTree(FrozenQueryView.of(spec, true)).at("/filterGroup/filters/0");
    var hidden = mapper.valueToTree(FrozenQueryView.of(spec, false)).at("/filterGroup/filters/0");
    assertThat(visible.at("/bounds/endExclusive").asText()).isEqualTo("2026-11-01T13:00:00.123Z");
    assertThat(visible.at("/relativeTime/mode").asText()).isEqualTo("ROLLING");
    assertThat(hidden.path("valueRedacted").asBoolean()).isTrue();
    assertThat(hidden.has("bounds") || hidden.has("relativeTime")).isFalse();
  }
}
