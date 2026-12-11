package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.request;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.resolvedForTest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.routing.RoutingContract.BindingForm;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingJson;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.ControlledChain;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * D03 minimal representatives for the plan-side fixed-condition ownership freeze: the
 * routing-resolution material (fixed/enforced predicates parsed by the catalog's JSON
 * round-trip) must not stay mutably aliased into the frame, a fixed candidate that cannot
 * be proven frozen must fail closed at begin before any source read, and a normal legal
 * fixed-IN condition must still complete. Real planner, real computation, real mapper and
 * real codec over the mocked external routing/source boundaries, mirroring the V02 shape.
 */
class PreviewCacheComputationFixedConditionFreezeTest {
  /** Fixed rejection message mirrored from the production freeze; carries no value detail. */
  private static final String MUTABLE_SCALAR_MESSAGE = "预览筛选值必须为不可变标量，请使用字符串、布尔或标准数值类型";

  @Test
  void unfreezableFixedCandidateFailsClosedAtBeginBeforeAnySourceRead() {
    ControlledChain chain = new ControlledChain();
    Filter unfreezable = new Filter("p_name", Operator.IN, List.of(new MutableDecimal()));
    when(chain.routing.resolveForPlan(any()))
        .thenReturn(chain.planned(resolutionWithFixedFilters(List.of(unfreezable))));

    assertThatThrownBy(() -> chain.computation.begin(42L, request(), "owner"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(MUTABLE_SCALAR_MESSAGE);
    verify(chain.routing).resolveForPlan(any()); // the real prepare returned; the freeze closed it
    verifyNoInteractions(chain.access); // no source read, so no publication path can start
  }

  @Test
  void legalFixedInStaysFrozenAndTheQueryStillCompletesWithOriginalValues() {
    ControlledChain chain = new ControlledChain();
    AtomicReference<List<Object>> parsedCandidates = new AtomicReference<>();
    Object neverReadIsNullOriginal = new Object() {
      @Override public String toString() { throw new AssertionError("IS_NULL 原值不允许被读取"); }
    };
    when(chain.routing.resolveForPlan(any()))
        .thenAnswer(call -> chain.planned(freshResolution(parsedCandidates, neverReadIsNullOriginal)));
    when(chain.access.read(anyLong(), any(), anyString())).thenAnswer(call -> {
      ReadRequest physical = call.getArgument(1);
      QuerySafety.validate(physical, List.of(new Field("p_name", ValueType.STRING, true)));
      String selected = (String) ((List<?>) physical.filters().get(0).value()).get(0);
      return new ReadResult(List.of(), List.of(Map.of("p_name", selected)), false, "COMPLETE", 0L);
    });

    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), "owner");
    Object physicalIn = frame.planA().physical().filters().get(0).value();
    Object bindingIn = frame.planA().binding().fixedFilters().get(0).value();
    assertThat(physicalIn).isEqualTo(List.of("a", "b"));
    assertThat(bindingIn).isEqualTo(List.of("a", "b"));
    assertThat(physicalIn).isNotSameAs(parsedCandidates.get()); // the routing-owned list is cut off
    parsedCandidates.get().set(0, "mutated-source"); // the source list itself stays writable
    assertThat(physicalIn).isEqualTo(List.of("a", "b"));
    assertThatThrownBy(() -> replaceFirstCandidate(physicalIn))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> replaceFirstCandidate(bindingIn))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(frame.planA().physical().filters().get(1).value()).isNull(); // IS_NULL bound to null
    assertThat(frame.planA().binding().fixedFilters().get(1).value()).isNull();

    var outcome = chain.computation.complete(frame); // normal legal fixed-IN control
    assertThat(outcome.response().rows()).containsExactly(Map.of("name", "a"));
    assertThat(outcome.classification().storageEligible()).isTrue();
  }

  @SuppressWarnings("unchecked")
  private static void replaceFirstCandidate(Object value) {
    ((List<Object>) value).set(0, "changed-query");
  }

  /** A resolution whose fixed IN survives the catalog's real JSON round-trip, plus a marker IS_NULL. */
  private static Resolution freshResolution(AtomicReference<List<Object>> parsedCandidates,
      Object isNullOriginal) {
    var base = resolvedForTest();
    var binding = base.binding();
    RoutingJson json = new RoutingJson(new ObjectMapper());
    BindingForm form = new BindingForm(binding.datasetId(), binding.dataSourceId(), binding.name(),
        binding.namespace(), binding.object(), binding.mapping(),
        List.of(new Filter("p_name", Operator.IN, List.of("a", "b"))), binding.scopeColumns(),
        binding.distribution(), true, binding.version(), null);
    BindingForm persisted = json.read(json.write(form), BindingForm.class);
    Filter parsedIn = persisted.fixedFilters().get(0);
    parsedCandidates.set((List<Object>) parsedIn.value()); // the mutable ArrayList the catalog parse built
    List<Filter> fixed = List.of(parsedIn, new Filter("p_name", Operator.IS_NULL, isNullOriginal));
    return resolutionWithFixedFilters(fixed);
  }

  private static Resolution resolutionWithFixedFilters(List<Filter> fixed) {
    var base = resolvedForTest();
    var binding = base.binding();
    BindingView view = new BindingView(binding.id(), binding.datasetId(), binding.dataSourceId(), binding.name(),
        binding.namespace(), binding.object(), binding.mapping(), fixed, binding.scopeColumns(),
        binding.distribution(), true, binding.version(), null);
    return new Resolution("RESOLVED", base.route(), view, base.candidates(),
        List.copyOf(fixed), base.versions());
  }

  private static final class MutableDecimal extends java.math.BigDecimal {
    private MutableDecimal() { super("1"); }
    @Override public String toString() { return "1"; }
  }
}
