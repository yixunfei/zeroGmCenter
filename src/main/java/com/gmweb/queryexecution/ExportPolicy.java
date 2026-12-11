package com.gmweb.queryexecution;

import com.gmweb.questions.QuestionContract.View;
import com.gmweb.questions.QuestionService;
import com.gmweb.datasource.RelativeTime;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.queryexecution.approval.FieldExportProfile;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.FieldPolicyService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
public class ExportPolicy {
  private final QuestionService questions;
  private final DatasetQueryPlanner planner;
  private final FieldPolicyService fields;
  private final AuthorizationService authorization;
  private final RoutingJson json;

  public ExportPolicy(
      QuestionService questions,
      DatasetQueryPlanner planner,
      FieldPolicyService fields,
      AuthorizationService authorization, RoutingJson json) {
    this.questions = questions;
    this.planner = planner;
    this.fields = fields;
    this.authorization = authorization;
    this.json = json;
  }

  /** 授权后的受理输入：题面视图与同一次规划产出的物理计划（受理事实的唯一 plan 来源）。 */
  public record Admission(View question, PreviewRequest definition, DatasetQueryPlanner.Prepared plan,
      String policyStamp, FieldExportProfile fieldProfile) {}

  /**
   * 受理授权（H20-EXPORT-APPROVAL-ADMISSION-WIRING / R1）：与 {@link #require} 完全相同的
   * 门禁语义，但把同一次 prepare 的计划返回给受理服务，作为 sourceHttp/
   * completeHttpPagination 与字段元数据的唯一事实来源，避免受理层二次规划产生双源。
   */
  public Admission admit(long id, long version, Map<String, Object> parameters) {
    requireExportAccess();
    var question = questions.getForExportAdmission(id, version);
    var definition = questions.bindParameters(question, parameters);
    var plan = requirePlan(question.datasetId(), definition, question.stamp(), List.of());
    var policy = review(question.datasetId(), definition);
    return new Admission(question, definition, plan, policy.fingerprint(), policy.profile());
  }

  private DatasetQueryPlanner.Prepared requirePlan(long datasetId, PreviewRequest definition, ExecutionStamp expected,
      List<RelativeTime.Bounds> windows) {
    var plan = windows.isEmpty() ? planner.prepare(datasetId, definition) : planner.prepareFrozen(datasetId, definition, windows);
    DatasetQueryPlanner.requireSame(expected, plan.summary().stamp());
    // Full HTTP export is admitted only for a registered pagination protocol — page/pageSize,
    // offset/limit or cursor token — whose completeness is proven by the explicit end marker
    // inside the cursor; an unregistered HTTP source keeps single-response preview semantics and
    // can never produce a complete full read.
    if ("HTTP_JSON".equals(plan.summary().sourceType())
        && (plan.physical() == null
            || (plan.physical().httpPagination() == null
                && plan.physical().httpOffsetPagination() == null
                && plan.physical().httpCursorPagination() == null)))
      throw new IllegalArgumentException("此 API 未登记完整分页协议，只能预览，不能创建完整导出任务");
    return plan;
  }

  /** 旧链门禁入口语义保持不变；不需要计划的调用方继续使用本方法。 */
  public View require(long id, long version) {
    return admit(id, version, Map.of()).question();
  }

  public void validate(DatasetJob job) {
    requireExportAccess();
    if (job.isRetainedQuestionRevision()) {
      questions.requireExportVisibility(job.getQuestionId(), job.getGameId());
      Spec frozen = json.read(job.getSpecJson(), Spec.class);
      if (frozen.definition() == null || frozen.stamp() == null || frozen.stamp().datasetId() != frozen.datasetId())
        throw new IllegalStateException("导出的冻结查询配置不可用");
      var plan = requirePlan(frozen.datasetId(), frozen.definition(), frozen.stamp(), frozen.relativeTimeBounds());
      if (plan.dataset().gameId() != job.getGameId()) throw new AccessDeniedException("导出的查询范围不可用");
      requirePolicyStamp(job, frozen.datasetId(), frozen.definition());
    } else {
      var question = questions.snapshot(job.getQuestionId(), job.getQuestionVersion());
      requirePlan(question.datasetId(), question.definition(), question.stamp(), List.of());
      requirePolicyStamp(job, question.datasetId(), question.definition());
    }
  }

  private void requirePolicyStamp(DatasetJob job, long dataset, PreviewRequest definition) {
    if (!Objects.equals(job.getPolicyStamp(), review(dataset, definition).fingerprint()))
      throw new IllegalStateException("字段权限或脱敏策略已变化，请重新创建导出");
  }

  private void requireExportAccess() {
    permission("query:read");
    permission("export:request");
  }

  public String fingerprint(View question) {
    return review(question.datasetId(), question.definition()).fingerprint();
  }

  private record FieldReview(String fingerprint, FieldExportProfile profile) {}

  private FieldReview review(long datasetId, PreviewRequest definition) {
    String resource = "dataset:" + datasetId;
    Set<String> names = new TreeSet<>(definition.fields());
    definition.allFilters().forEach(filter -> names.add(filter.field()));
    if (definition.filterGroup() != null) names.addAll(definition.filterGroup().scopeFields());
    definition.sort().forEach(sort -> names.add(sort.field()));
    var aggregation = definition.aggregation();
    if (aggregation != null) {
      names.addAll(aggregation.groups());
      aggregation.metrics().stream()
          .filter(metric -> metric.field() != null)
          .forEach(metric -> names.add(metric.field()));
    }
    List<String> decisions = new ArrayList<>();
    boolean masked = false;
    for (String name : names)
      for (var action :
          List.of(
              FieldPolicyService.Action.VIEW,
              FieldPolicyService.Action.SEARCH,
              FieldPolicyService.Action.EXPORT)) {
        var decision = fields.decide(resource, name, action);
        if (action == FieldPolicyService.Action.EXPORT) {
          if (!decision.allowed()) throw new AccessDeniedException("字段不允许导出: " + name);
          masked |= decision.masked();
        }
        decisions.add(name + ":" + action + ":" + decision);
      }
    try {
      String fingerprint = HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(decisions.toString().getBytes(StandardCharsets.UTF_8)));
      return new FieldReview(fingerprint, masked ? FieldExportProfile.SENSITIVE_OR_MASKED : FieldExportProfile.CLEAN);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  public void permission(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }
}
