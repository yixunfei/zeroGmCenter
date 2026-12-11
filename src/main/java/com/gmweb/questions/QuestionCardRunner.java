package com.gmweb.questions;

import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.questions.DashboardContract.CardDetails;
import com.gmweb.questions.DashboardContract.CardParams;
import com.gmweb.questions.DashboardContract.CardResult;
import com.gmweb.questions.DashboardContract.CardStatus;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetQueryService;
import com.gmweb.routing.DatasetQueryService.PinnedRead;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.TenantContext;
import com.gmweb.service.FieldPolicyService.Decision;
import java.util.Map;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/** Executes a card's pinned query and checks its pending response under current access. */
@Service
public class QuestionCardRunner {
  private final DatasetQuestionRepository questions;
  private final QuestionAccess access;
  private final DatasetQueryService executor;
  private final DatasetQueryPlanner planner;
  private final DatasetFieldAccess fields;
  private final RoutingJson json;

  public QuestionCardRunner(DatasetQuestionRepository questions, QuestionAccess access, DatasetQueryService executor,
      DatasetQueryPlanner planner, DatasetFieldAccess fields, RoutingJson json) {
    this.questions = questions; this.access = access; this.executor = executor;
    this.planner = planner; this.fields = fields; this.json = json;
  }

  public PinnedRead run(DatasetQuestion question, DashboardCard card, String actor) {
    return executor.readPinnedForDelivery(question.getDatasetId(), request(question, card), stamp(card), actor);
  }

  ReadResult drilldown(DashboardCard card, CardDetails details, String actor) {
    var pinned = readablePinnedCard(card);
    ReadResult result = executor.drilldown(pinned.datasetId(), pinned.request(), stamp(card),
        details.group(), details.drilldownToken(), actor);
    readablePinnedCard(card);
    return result;
  }

  private record PinnedCard(long datasetId, PreviewRequest request) {}

  private PinnedCard readablePinnedCard(DashboardCard card) {
    DatasetQuestion question = questions.findByTenantIdAndId(TenantContext.require(), card.getQuestionId())
        .orElseThrow(DashboardService.Changed::new);
    access.requireQuestionVisible(question);
    PreviewRequest merged = request(question, card);
    access.requireDefinitionReadable(question, merged);
    if (question.getVersion() != card.getQuestionVersion()) throw new DashboardService.Changed();
    return new PinnedCard(question.getDatasetId(), merged);
  }

  record Completion(CardResult result, Map<String, Decision> projection) {
    Completion(CardResult result) { this(result, Map.of()); }
  }

  CardResult reviewDelivery(DashboardCard card, Completion completion) {
    CardResult result = completion.result();
    if (result.status() == CardStatus.FORBIDDEN || result.status() == CardStatus.DELETED) return result;
    // Read committed access after all workers have finished or timed out.
    DatasetQuestion current = questions.findByTenantIdAndId(TenantContext.require(), card.getQuestionId()).orElse(null);
    if (current == null) return withheld(card, CardStatus.DELETED, "引用的查询已删除", null);
    try {
      access.requireQuestionVisible(current);
      PreviewRequest merged = request(current, card);
      access.requireDefinitionReadable(current, merged);
      if (current.getVersion() != card.getQuestionVersion())
        return withheld(card, CardStatus.DRIFTED, "查询已更新，需重新校验卡片", current.getVersion());
      if (result.status() != CardStatus.OK) return result;

      var prepared = planner.prepare(current.getDatasetId(), merged);
      DatasetQueryPlanner.requireSame(stamp(card), prepared.summary().stamp());
      if (merged.aggregation() == null && !completion.projection().equals(fields.viewDecisions(current.getDatasetId(), merged.fields())))
        return withheld(card, CardStatus.FAILED, "字段读取策略已更新，请刷新看板", current.getVersion());
      return result;
    } catch (AccessDeniedException denied) {
      return withheld(card, CardStatus.FORBIDDEN, null, null);
    } catch (IllegalArgumentException | IllegalStateException stale) {
      return withheld(card, CardStatus.DRIFTED, "查询配置或执行范围已更新，请重新校验卡片", null);
    }
  }

  private static CardResult withheld(DashboardCard card, CardStatus status, String reason, Long version) {
    return new CardResult(card.getId(), card.getPosition(), status, null, reason, version);
  }

  private PreviewRequest request(DatasetQuestion question, DashboardCard card) {
    return DashboardCardParamsContract.merge(json.read(question.getDefinitionJson(), PreviewRequest.class),
        json.read(card.getParamsJson(), CardParams.class));
  }

  private ExecutionStamp stamp(DashboardCard card) { return json.read(card.getStampJson(), ExecutionStamp.class); }
}
