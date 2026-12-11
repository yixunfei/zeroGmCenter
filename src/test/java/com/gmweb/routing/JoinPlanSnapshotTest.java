package com.gmweb.routing;

import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.questions.SavedQuerySnapshot;
import com.gmweb.routing.JoinContract.JoinInputRef;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinPlan.BudgetSpec;
import com.gmweb.routing.JoinPlan.Dependency;
import com.gmweb.routing.JoinPlan.FrozenVersions;
import com.gmweb.routing.JoinPlan.OutputColumn;
import com.gmweb.routing.JoinPlan.Plan;
import com.gmweb.routing.JoinPlan.SidePlan;
import com.gmweb.routing.JoinRejection.Code;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Value-object, audit and structure contract of the join planning slice
 * (H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION R1, design R3 §1.1/§5.3/§5.4/§7.1).
 */
class JoinPlanSnapshotTest {
  private static final Context CTX = new Context(1L, "region-a", "channel-a", 10L);

  @AfterEach void clearContext() { TenantContext.clear(); }

  // ---------------------------------------------------------------- request contract (design A)

  /**
   * The request can only name two saved dataset queries by id and row version plus logical key fields. There is no
   * field for SQL, a physical object, a namespace, a connection/route/binding id, an aggregation, a filter, a sort or a
   * third input, and the join type has exactly the two case-sensitive spellings of the accepted design.
   */
  @Test void theRequestContractCarriesNoPhysicalOrSupplementalTarget() {
    assertThat(JoinRequest.class.getRecordComponents()).extracting(component -> component.getName())
        .containsExactly("joinType", "left", "right", "outputLimit");
    assertThat(JoinInputRef.class.getRecordComponents()).extracting(component -> component.getName())
        .containsExactly("questionId", "questionVersion", "keyFields");
    assertThat(JoinType.values()).containsExactly(JoinType.INNER, JoinType.LEFT);
    assertThat(JoinContract.MIN_KEY_FIELDS).isEqualTo(1);
    assertThat(JoinContract.MAX_KEY_FIELDS).isEqualTo(3);
    assertThat(JoinContract.MIN_OUTPUT_LIMIT).isEqualTo(1);
    assertThat(JoinContract.MAX_OUTPUT_LIMIT).isEqualTo(200);
    assertThat(JoinContract.RIGHT_PREFIX).isEqualTo("right.");
    assertThat(JoinContract.columnIdentity(Side.LEFT, "name")).isEqualTo("name");
    assertThat(JoinContract.columnIdentity(Side.RIGHT, "name")).isEqualTo("right.name");
  }

  /** A malformed key list is refused by the contract, not by an NPE from the record itself. */
  @Test void theInputRefKeepsANullTolerantUnmodifiableCopy() {
    List<String> mutable = new ArrayList<>(Arrays.asList("a", null));

    JoinInputRef reference = new JoinInputRef(1L, 0L, mutable);
    mutable.add("injected");

    assertThat(reference.keyFields()).containsExactly("a", null);
    assertThatThrownBy(() -> reference.keyFields().add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(new JoinInputRef(1L, 0L, null).keyFields()).isNull();
  }

  // ---------------------------------------------------------------- plan immutability (design H)

  @Test void aSidePlanFreezesEveryListMapAndFilterValueItIsGivenDirectly() {
    List<Object> candidates = new ArrayList<>(List.of("zh"));
    List<String> projection = new ArrayList<>(List.of("name"));
    Map<String, String> mapping = new LinkedHashMap<>();
    mapping.put("name", "player_name");

    SidePlan side = sidePlan(projection, mapping, candidates);

    candidates.set(0, "mutated");
    projection.add("injected");
    mapping.put("name", "changed");

    assertThat(side.projection()).containsExactly("name");
    assertThat(side.fieldMapping()).containsEntry("name", "player_name");
    assertThat(side.userFilters()).containsExactly(new Filter("lang", Operator.IN, List.of("zh")));
    assertThat(side.physicalQuery().filters())
        .containsExactly(new Filter("lang", Operator.IN, List.of("zh")));
    assertThatThrownBy(() -> writeBack(side.userFilters().get(0).value()))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> writeBack(side.physicalQuery().filters().get(0).value()))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> side.fieldMapping().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> side.keyFields().add("x")).isInstanceOf(UnsupportedOperationException.class);
  }

  /** Attempts to write back into a frozen nested filter value; the plan's copy must refuse it. */
  @SuppressWarnings("unchecked")
  private static void writeBack(Object value) { ((List<Object>) value).add("write-back"); }

  /** The saved query snapshot is a value copy: the parsed row's own lists cannot be reached or written back. */
  @Test void theSavedQuerySnapshotIsAValueCopyOfOneRow() {
    List<String> fields = new ArrayList<>(List.of("name"));
    List<Filter> filters = new ArrayList<>(List.of(new Filter("lang", Operator.EQ, "zh")));
    Map<String, Long> versions = new LinkedHashMap<>(Map.of("dataset", 1L, "route", 2L, "binding", 3L,
        "connection", 4L));
    PreviewRequest definition = new PreviewRequest(CTX, fields, filters, List.of(), 20);
    ExecutionStamp stamp = new ExecutionStamp(7L, 2L, 3L, 4L, versions);

    SavedQuerySnapshot snapshot = new SavedQuerySnapshot(11L, 3L, 7L, 1L, definition, stamp);
    fields.add("injected");
    filters.clear();
    versions.put("dataset", 99L);

    assertThat(snapshot.definition().fields()).containsExactly("name");
    assertThat(snapshot.definition().filters()).containsExactly(new Filter("lang", Operator.EQ, "zh"));
    assertThat(snapshot.stamp().versions()).containsEntry("dataset", 1L);
    assertThatThrownBy(() -> snapshot.definition().fields().add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> snapshot.stamp().versions().put("dataset", 1L))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(new SavedQuerySnapshot(1L, 0L, 1L, 1L, null, null).definition()).isNull();
  }

  @Test void thePlanDigestCoversRestrictedIdentityFactsOnly() {
    Plan plan = plan();

    assertThat(plan.auditDigest()).hasSize(64);
    assertThat(JoinPlan.digestOf(JoinPlan.canonicalDigestText(plan))).isEqualTo(plan.auditDigest());
    assertThat(JoinPlan.canonicalDigestText(plan))
        .contains("question=11=0", "versions=1.1.1.1", "policyStamp=policy-7")
        .doesNotContain("gamedb", "player_s", "zh", "SELECT", "password");
    assertThat(JoinPlan.digestOf("other")).isNotEqualTo(plan.auditDigest());
  }

  @Test void theBudgetSpecificationIsIndependentOfTheSavedPreviewLimit() {
    BudgetSpec budget = BudgetSpec.initial(200, 30, 10);

    assertThat(budget.buildRows()).isEqualTo(1_000L);
    assertThat(budget.buildBytes()).isEqualTo(1_000_000L);
    assertThat(budget.probeRows()).isEqualTo(10_000L);
    assertThat(budget.probeBytes()).isEqualTo(1_000_000L);
    assertThat(budget.outputRows()).isEqualTo(200L);
    assertThat(budget.outputBytes()).isEqualTo(1_000_000L);
    assertThat(budget.deadlineSeconds()).isEqualTo(10);
  }

  // ---------------------------------------------------------------- audit (design I)

  /** Exactly one restricted record per refusal; no lifecycle record exists in this slice. */
  @Test void oneRefusalWritesExactlyOneRestrictedRejectionRecord() {
    AuditService audit = mock(AuditService.class);
    TenantContext.set(1L);
    TenantContext.setActor("tester");
    JoinRejection rejection = JoinRejection.of(Code.DUPLICATE_SOURCE, "mjoin-1", Side.RIGHT);
    JoinRequest request = new JoinRequest(JoinType.LEFT, new JoinInputRef(11L, 0L, List.of("name")),
        new JoinInputRef(12L, 2L, List.of("name")), 20);

    new JoinAudit(audit).rejected(rejection, request);

    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(audit).record(eq("tester"), eq("JOIN_REJECTED"), eq("mjoin-1"), detail.capture());
    verifyNoMoreInteractions(audit);
    assertThat(detail.getValue()).isEqualTo("joinId=mjoin-1,left=11=0,right=12=2,failedSide=RIGHT,"
        + "code=JOIN_DUPLICATE_SOURCE,buildRows=0,probeRows=0,outputRows=0,outputBytes=0,"
        + "fields=0,leaseAttempts=0,dispatches=0,rowQueries=0");
    assertThat(detail.getValue()).doesNotContain("gamedb", "player", "zh", "SELECT", "password", "Bearer");
  }

  /** A shape refusal that names no question, and an audit store failure, both pass through unchanged. */
  @Test void anIncompleteRequestAndAFailingAuditStoreArePassedThrough() {
    AuditService audit = mock(AuditService.class);
    TenantContext.clear();

    new JoinAudit(audit).rejected(JoinRejection.of(Code.REQUEST_INVALID, "mjoin-2", null), null);

    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(audit).record(eq("system"), eq("JOIN_REJECTED"), eq("mjoin-2"), detail.capture());
    assertThat(detail.getValue()).contains("left=none,right=none,failedSide=none,code=JOIN_REQUEST_INVALID");

    when(audit.record(anyString(), anyString(), anyString(), anyString()))
        .thenThrow(new IllegalStateException("审计存储不可用"));
    assertThatThrownBy(() -> new JoinAudit(audit).rejected(JoinRejection.of(Code.FORBIDDEN, "mjoin-3", null), null))
        .isInstanceOf(IllegalStateException.class).hasMessage("审计存储不可用");
    verify(audit, times(2)).record(anyString(), anyString(), anyString(), anyString());
  }

  /**
   * H06-BOUNDED-JOIN-EXECUTION R1 updated this gate. The plan slice asserted that no lifecycle writer existed at all;
   * design R3 §5.3 gives the executor exactly four lifecycle actions, so the gate now names them instead. What the
   * original assertion really protected is unchanged and still checked here and above: a planning refusal writes one
   * {@code JOIN_REJECTED} and nothing else, there is no continuation or page writer, and there is no restricted-success
   * action beside the one real success terminal.
   */
  @Test void theAuditActionsAreExactlyTheAcceptedLifecycleSetWithoutContinuationOrRestrictedSuccess() {
    List<String> actions = Arrays.stream(JoinAudit.class.getDeclaredFields())
        .filter(field -> field.getType() == String.class)
        .map(java.lang.reflect.Field::getName).sorted().toList();

    assertThat(actions).containsExactly("ACTION_CANCELLED", "ACTION_COMPLETED", "ACTION_FAILED", "ACTION_REJECTED",
        "ACTION_STARTED");
    assertThat(Arrays.stream(JoinAudit.class.getDeclaredMethods())
        .filter(method -> java.lang.reflect.Modifier.isPublic(method.getModifiers()))
        .map(java.lang.reflect.Method::getName))
        .containsExactlyInAnyOrder("rejected", "started", "terminal", "newJoinId");
    assertThat(Arrays.stream(JoinAudit.class.getDeclaredMethods()).map(java.lang.reflect.Method::getName))
        .noneMatch(name -> name.matches("(?i).*(page|continuation|preview).*"));
    assertThat(actions).noneMatch(name -> name.matches("(?i).*(preview|partial|bounded|has_more|hasmore).*"));
    assertThat(JoinAudit.newJoinId()).startsWith("mjoin-");
  }

  /** The planning-stage codes and their fixed messages are exactly the accepted design table (design §5.4). */
  @Test void thePlanningStageCodesAndMessagesMatchTheAcceptedDesign() {
    assertThat(Code.REQUEST_INVALID.code()).isEqualTo("JOIN_REQUEST_INVALID");
    assertThat(Code.FORBIDDEN.code()).isEqualTo("JOIN_FORBIDDEN");
    assertThat(Code.NOT_FOUND.code()).isEqualTo("JOIN_NOT_FOUND");
    assertThat(Code.AMBIGUOUS.code()).isEqualTo("JOIN_AMBIGUOUS");
    assertThat(Code.REBINDED.code()).isEqualTo("JOIN_REBINDED");
    assertThat(Code.DUPLICATE_SOURCE.code()).isEqualTo("JOIN_DUPLICATE_SOURCE");
    assertThat(Code.COLUMN_COLLISION.code()).isEqualTo("JOIN_COLUMN_COLLISION");
    assertThat(Code.CONTRACT_MISMATCH.code()).isEqualTo("JOIN_CONTRACT_MISMATCH");
    assertThat(Code.CURSOR_UNSUPPORTED.code()).isEqualTo("JOIN_CURSOR_UNSUPPORTED");
    assertThat(Code.values()).hasSize(9);
    assertThat(Code.REQUEST_INVALID.message()).isEqualTo("关联查询请求不完整或超出限制");
    assertThat(Code.FORBIDDEN.message()).isEqualTo("当前账号没有关联两侧的读取授权");
    assertThat(Code.NOT_FOUND.message()).isEqualTo("所选查询或数据范围不存在或未启用");
    assertThat(Code.AMBIGUOUS.message()).isEqualTo("所选范围存在歧义，已阻止读取");
    assertThat(Code.REBINDED.message()).isEqualTo("查询依赖的绑定或版本已变更，请重新校验保存后运行");
    assertThat(Code.DUPLICATE_SOURCE.message()).isEqualTo("两侧解析到同一数据范围，已阻止读取");
    assertThat(Code.COLUMN_COLLISION.message()).isEqualTo("关联输出列名冲突，已阻止读取");
    assertThat(Code.CONTRACT_MISMATCH.message()).isEqualTo("两侧键不能按同一契约关联");
    assertThat(Code.CURSOR_UNSUPPORTED.message()).isEqualTo("该侧数据源不支持关联执行所需的验证游标");
  }

  /** Planning holds no session, cursor, lease or connector-session dependency (design §7.1). */
  @Test void thePlannerHoldsNoSessionLeaseOrCursorDependency() {
    assertThat(Arrays.stream(JoinPlanner.class.getDeclaredFields()).map(field -> field.getType().getSimpleName()))
        .noneMatch(type -> type.contains("Session") || type.contains("Cursor") || type.contains("Lease"));
    assertThat(JoinPlanner.class.getDeclaredConstructors()).hasSize(1);
  }

  // ---------------------------------------------------------------- fixtures

  private static SidePlan sidePlan(List<String> projection, Map<String, String> mapping, List<Object> candidates) {
    return new SidePlan(Side.LEFT, JoinContract.SIDE_STATUS_NOT_RUN, 11L, 0L, 7L, 1L, "players", CTX, 1L, 2L, 3L,
        "gamedb", "player_s200", ConnectorType.MYSQL.name(), 10,
        new Dependency(1L, 2L, 3L, new FrozenVersions(1L, 1L, 1L, 1L), "policy-7", true), "policy-7", projection,
        List.of("name"), List.of("player_name"), mapping,
        List.of(new Filter("lang", Operator.IN, candidates)), List.of(),
        List.of(new Filter("lang", Operator.IN, candidates)),
        20, new ReadRequest("gamedb", "player_s200", List.of("player_name"),
            List.of(new Filter("lang", Operator.IN, candidates)), List.of(), 20));
  }

  private static Plan plan() {
    Plan draft = new Plan("mjoin-1", JoinContract.STATE_PLANNED, JoinType.INNER, 20,
        List.of(new OutputColumn("name", Side.LEFT, "name", "player_name"),
            new OutputColumn("right.name", Side.RIGHT, "name", "reward_name")),
        BudgetSpec.initial(20, 10, 10), sidePlan(List.of("name"), Map.of("name", "player_name"), new ArrayList<>()),
        sidePlan(List.of("name"), Map.of("name", "reward_name"), new ArrayList<>()), "", Instant.now());
    return new Plan(draft.joinId(), draft.state(), draft.joinType(), draft.outputLimit(), draft.columns(),
        draft.budget(), draft.left(), draft.right(), JoinPlan.digestOf(JoinPlan.canonicalDigestText(draft)),
        draft.createdAt());
  }
}
