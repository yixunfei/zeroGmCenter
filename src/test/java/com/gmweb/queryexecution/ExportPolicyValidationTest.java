package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.gmweb.questions.QuestionContract.View;
import com.gmweb.questions.QuestionService;
import com.gmweb.questions.SavedQuerySnapshot;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewPlan;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.FieldPolicyService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

class ExportPolicyValidationTest {
  private final QuestionService questions = mock(QuestionService.class);
  private final DatasetQueryPlanner planner = mock(DatasetQueryPlanner.class);
  private final FieldPolicyService fields = mock(FieldPolicyService.class);
  private final ExportPolicy policy = new ExportPolicy(questions, planner, fields, mock(AuthorizationService.class), null);
  private final PreviewRequest request = new PreviewRequest(new Context(null, null, null, null),
      List.of("name"), List.of(), List.of(), 20);
  private final ExecutionStamp stamp = new ExecutionStamp(5, 6, 7, 8, Map.of("dataset", 1L));

  @Test void oneVersionedSnapshotAndOneFingerprintAreUsedPerLiveValidation() {
    var plan = new PreviewPlan(5, "Players", "MYSQL", "primary", request.context(), 20, 1000, 5,
        0, "CURSOR", stamp, List.of());
    when(questions.snapshot(3, 2L)).thenReturn(new SavedQuerySnapshot(3, 2, 5, 1, request, stamp));
    when(planner.prepare(5, request)).thenReturn(new DatasetQueryPlanner.Prepared(null, null, null, plan));
    var visible = new FieldPolicyService.Decision(true, false, null, null);
    when(fields.decide(eq("dataset:5"), eq("name"), any())).thenReturn(visible);
    var prior = mock(View.class);
    when(prior.datasetId()).thenReturn(5L);
    when(prior.definition()).thenReturn(request);
    var job = job();
    job.setPolicyStamp(policy.fingerprint(prior));
    clearInvocations(fields);

    policy.validate(job);

    verify(questions).snapshot(3, 2L);
    verifyNoMoreInteractions(questions);
    verify(planner).prepare(5, request);
    verify(fields, times(3)).decide(eq("dataset:5"), eq("name"), any());

    when(fields.decide("dataset:5", "name", FieldPolicyService.Action.EXPORT))
        .thenReturn(new FieldPolicyService.Decision(false, false, null, "revoked"));
    assertThatThrownBy(() -> policy.validate(job)).isInstanceOf(AccessDeniedException.class);
  }

  @Test void aChangedSavedVersionStopsBeforePlanningOrReadingFieldPolicies() {
    when(questions.snapshot(3, 2L)).thenThrow(new IllegalStateException("保存的查询已被修改"));
    assertThatThrownBy(() -> policy.validate(job())).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("已被修改");
    verifyNoInteractions(planner, fields);
  }

  private static DatasetJob job() {
    var job = new DatasetJob();
    job.setQuestionId(3L);
    job.setQuestionVersion(2L);
    return job;
  }
}
