package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinExecuteFailure.Facts;
import com.gmweb.routing.JoinPlan.OutputColumn;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class JoinQueryControllerTest {
  private static final UUID ID = UUID.randomUUID();
  private static final String PATH = "/api/data-platform/joins/" + ID;
  private static final String VALID = """
      {"joinType":"INNER","left":{"questionId":1,"questionVersion":0,"keyFields":["id"]},
       "right":{"questionId":2,"questionVersion":4,"keyFields":["player"]},"outputLimit":2}
      """;
  private final JoinQueryService joins = mock(JoinQueryService.class);
  private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new JoinQueryController(joins, new ObjectMapper())).build();

  @Test void exposesLogicalColumnsAndRowsWithoutTheInternalPlan() throws Exception {
    var facts = new Facts("mjoin-1", 1, 0, 2, 4, 2, 4, 2, 2, 1, 1, 1, 25, List.of());
    when(joins.execute(eq(ID), eq("reader"), any())).thenReturn(new JoinExecuteResult("mjoin-1", "COMPLETED",
        JoinType.INNER, 2, List.of(new OutputColumn("id", Side.LEFT, "id", "internal_id")),
        List.of(Map.of("id", 7)), 1, 25, 1, 1, "COMPLETE", false, facts));

    var response = mvc.perform(post(PATH).principal(() -> "reader").contentType(MediaType.APPLICATION_JSON).content(VALID))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.columns[0]").value("id"))
        .andExpect(jsonPath("$.data.rows[0].id").value(7)).andExpect(jsonPath("$.diagnostics.completeness").value("COMPLETE"))
        .andReturn().getResponse().getContentAsString();
    assertThat(response).doesNotContain("internal_id", "physicalName", "scannedBuildRows", "leftQuestion");
    var request = ArgumentCaptor.forClass(JoinRequest.class);
    verify(joins).execute(eq(ID), eq("reader"), request.capture());
    assertThat(request.getValue().left().questionVersion()).isZero();
    assertThat(request.getValue().right().keyFields()).containsExactly("player");
  }

  @ParameterizedTest
  @ValueSource(strings = {"unknown-field", "duplicate-key", "coerced-version", "trailing-json"})
  void rejectsWireShapesOutsideTheExplicitContract(String variant) throws Exception {
    String invalid = switch (variant) {
      case "unknown-field" -> VALID.replace("\"keyFields\":[\"id\"]", "\"keyFields\":[\"id\"],\"table\":\"private\"");
      case "duplicate-key" -> VALID.replace("\"outputLimit\":2", "\"outputLimit\":2,\"outputLimit\":3");
      case "coerced-version" -> VALID.replace("\"questionVersion\":0", "\"questionVersion\":\"0\"");
      default -> VALID + "{}";
    };
    when(joins.execute(eq(ID), eq("reader"), any())).thenAnswer(invocation -> {
      JoinRequest parsed = invocation.getArgument(2);
      assertThat(parsed == null || parsed.left() == null).isTrue();
      throw new JoinRejection(JoinRejection.Code.REQUEST_INVALID, "mjoin-1", null);
    });

    mvc.perform(post(PATH).principal(() -> "reader").contentType(MediaType.APPLICATION_JSON).content(invalid))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("JOIN_REQUEST_INVALID"))
        .andExpect(jsonPath("$.data").doesNotExist());
  }

  @Test void hidesJoinFactsOnAForbiddenSideAndBindsCancellationToThePrincipal() throws Exception {
    when(joins.execute(eq(ID), eq("reader"), any())).thenThrow(new JoinRejection(JoinRejection.Code.FORBIDDEN,
        "mjoin-private", Side.RIGHT));
    when(joins.cancel(ID, "reader")).thenReturn(true);

    mvc.perform(post(PATH).principal(() -> "reader").contentType(MediaType.APPLICATION_JSON).content(VALID))
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("JOIN_FORBIDDEN"))
        .andExpect(jsonPath("$.diagnostics").doesNotExist()).andExpect(jsonPath("$.data").doesNotExist());
    mvc.perform(delete(PATH).principal(() -> "reader"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(true));
    verify(joins).cancel(ID, "reader");
  }
}
