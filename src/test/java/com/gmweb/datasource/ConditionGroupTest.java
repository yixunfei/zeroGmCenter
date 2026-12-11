package com.gmweb.datasource;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ConditionGroupTest {
  private static final ObjectMapper JSON = new ObjectMapper();

  @Test void readsNestedGroupsWithExactNumericValues() throws Exception {
    var group = JSON.readValue("""
        {"logic":"OR","groups":[{"logic":"AND","filters":[
          {"field":"score","operator":"GTE","value":10000000000000000.1234567},
          {"field":"id","operator":"IN","value":[1,9007199254740993]}
        ]}]}
        """, ConditionGroup.class);
    assertThat(group.logic()).isEqualTo(ConditionGroup.Logic.OR);
    assertThat(group.leaves().get(0).value()).isEqualTo(new BigDecimal("10000000000000000.1234567"));
    assertThat(JSON.readValue(JSON.writeValueAsString(group), ConditionGroup.class)).isEqualTo(group);
  }

  @Test void rejectsEmptyOverdeepDuplicateAndOversizedShapes() {
    String leaf = """
        {"logic":"AND","filters":[{"field":"score","operator":"GT","value":1}]}
        """;
    String deep = "{\"logic\":\"AND\",\"groups\":[".repeat(4) + leaf + "]}".repeat(4);
    for (String invalid : new String[]{"{\"logic\":\"AND\"}", deep, leaf.replace("\"value\":1", "\"value\":{}"),
        leaf.replace("\"logic\":\"AND\"", "\"logic\":\"AND\",\"logic\":\"OR\""),
        "{\"logic\":\"AND\",\"groups\":[" + (leaf + ",").repeat(30) + leaf + "]}"}) {
      assertThatThrownBy(() -> JSON.readValue(invalid, ConditionGroup.class))
          .isInstanceOf(com.fasterxml.jackson.databind.exc.MismatchedInputException.class);
    }
  }

  @Test void roundTripsOnlyRegisteredLogicalScopeFields() throws Exception {
    String json = """
        {"logic":"NESTED_AND","nestedScopeField":"actor","filters":[{"field":"actor","operator":"EQ","value":"Ada"}]}
        """;
    var group = JSON.readValue(json, ConditionGroup.class);
    assertThat(group.scopeFields()).containsExactly("actor");
    assertThat(JSON.readValue(JSON.writeValueAsBytes(group), ConditionGroup.class)).isEqualTo(group);
    for (String invalid : new String[]{json.replace("\"nestedScopeField\":\"actor\",", ""),
        json.replace("NESTED_AND", "AND"), json.replace("\"actor\",\"filters\"", "\"actor\",\"expectedNestedPaths\":[\"a\"],\"filters\"")}) {
      assertThatThrownBy(() -> JSON.readValue(invalid, ConditionGroup.class))
          .isInstanceOf(com.fasterxml.jackson.databind.exc.MismatchedInputException.class);
    }
  }
}
