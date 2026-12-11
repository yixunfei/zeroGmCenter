package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.dataset;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.key;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.request;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.storeablePublication;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.ControlledChain;
import com.gmweb.routing.cache.PreviewCacheValueCodec.Payload;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * H07-PREVIEW-CACHE-REUSE D01: the publication carrier itself. Every publication here comes
 * from a real {@link PreviewCacheComputation} outcome over the real planner/mapper/codec via
 * the package-private {@code fromOutcome} — the only construction path. These tests prove:
 * the key/stamp/snapshot/scope are all derived from that one computation's own frozen frame
 * (not from externally supplied material), the subject scope must equal the computation's
 * actor, there is no public constructor or forged-composition factory, later rewrites of the
 * caller's mutable request cannot change the bound result, the plan reachable through
 * {@code planA()} is a module-owned frozen copy whose nested collections reject writes, the
 * stamp's version map is defensively copied, each {@code toResponse()} projects fresh
 * five-component containers
 * with the historical elapsedMs passed through, and {@code toString()} leaks no subject,
 * request, policy content or data values.
 */
class PreviewCachePublicationTest {

  /** The carrier binds exactly what that computation produced: key, stamp, S_F, tenant, subject, payload. */
  @Test
  void fromOutcomeBindsKeyStampSnapshotScopeAndPayloadOfThatComputation() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("u1", List.of(row("p_name", "玩家甲")));
    PreviewCacheComputation.Outcome outcome = chain.compute("u1");
    PreviewCachePublication publication = PreviewCachePublication.fromOutcome(TENANT, "u1", outcome);

    assertThat(publication.tenant()).isEqualTo(TENANT);
    assertThat(publication.subject()).isEqualTo("u1");
    assertThat(publication.kind()).isEqualTo(PreviewCacheValueCodec.OutcomeKind.STOREABLE);
    assertThat(publication.storageEligible()).isTrue();
    assertThat(publication.hasPayload()).isTrue();
    // The key is derived from that computation's own begin frame and equals the independently
    // built canonical key over the same frozen material — not from anything the caller passes.
    assertThat(publication.key()).isEqualTo(key(TENANT, "u1"));
    assertThat(publication.stamp()).isEqualTo(outcome.stamp());
    assertThat(publication.stamp().datasetId()).isEqualTo(42L);
    assertThat(publication.policySnapshot().sameAs(outcome.policySnapshot())).isTrue();
    assertThat(publication.payload()).isSameAs(outcome.classification().payload());
    assertThat(publication.payload().rows().get(0)).containsEntry("name", "玩家甲");
  }

  /** The subject scope must equal that computation's own actor; another subject is refused. */
  @Test
  void subjectScopeMustEqualTheComputationActor() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("actor-a", List.of(row("p_name", "玩家甲")));
    PreviewCacheComputation.Outcome outcome = chain.compute("actor-a");
    assertThatThrownBy(() -> PreviewCachePublication.fromOutcome(TENANT, "actor-b", outcome))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("actor");
  }

  /** No public constructor and no public factory: a "verified" publication cannot be forged. */
  @Test
  void noPublicConstructorExists() {
    assertThat(PreviewCachePublication.class.getConstructors()).isEmpty();
    // exactly one declared constructor, the implicit package-visible one
    assertThat(PreviewCachePublication.class.getDeclaredConstructors()).hasSize(1);
    assertThat(java.lang.reflect.Modifier.isPublic(
        PreviewCachePublication.class.getDeclaredConstructors()[0].getModifiers())).isFalse();
  }

  /** Mutating the caller's mutable request list after begin cannot change the bound key or payload. */
  @Test
  void rewritingTheMutableRequestAfterBeginCannotChangeThePublication() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("mut", List.of(row("p_name", "玩家甲")));
    List<String> fields = new ArrayList<>(List.of("name"));
    PreviewRequest mutableRequest = new PreviewRequest(request().context(), fields,
        List.of(), List.of(), 10);
    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, mutableRequest, "mut");
    fields.add("level"); // the frame was frozen at begin; this rewrite must not matter
    PreviewCacheComputation.Outcome outcome = chain.computation.complete(frame);
    PreviewCachePublication publication = PreviewCachePublication.fromOutcome(TENANT, "mut", outcome);

    assertThat(publication.key()).isEqualTo(key(TENANT, "mut")); // same frozen request material
    assertThat(publication.payload().rows().get(0)).containsEntry("name", "玩家甲");
  }

  /**
   * R2 minimal representative: the real plan reachable through {@code planA()} is module-owned.
   * The planner's own nested collections (catalog dataset fields, physical predicate list,
   * binding mapping, stamp version map) are frozen into unmodifiable copies at begin, so the
   * public getter cannot write the executed query, the mapped schema, the evidence or the key
   * back into the computation, and the same real chain still produces the original result
   * under the original key.
   */
  @Test
  void framePlanGettersNeverReexposeThePlannerOwnedCollections() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("bound", List.of(row("p_name", "玩家甲")));
    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), "bound");

    assertThatThrownBy(() -> frame.planA().physical().filters()
        .add(new Filter("p_name", Operator.EQ, "changed-query")))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> frame.planA().dataset().fields().clear())
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> frame.planA().binding().mapping().clear())
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> frame.planA().summary().stamp().versions().put("dataset", 99L))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(frame.planA().physical().filters()).isEmpty(); // D still reads the frozen plan
    assertThat(frame.planA().dataset().fields()).extracting(Field::name)
        .containsExactly("name", "level", "balance");
    assertThat(frame.planA().binding().mapping()).hasSize(1);
    assertThat(frame.planA().summary().stamp().versions()).containsEntry("dataset", 1L);

    PreviewCachePublication publication =
        PreviewCachePublication.fromOutcome(TENANT, "bound", chain.computation.complete(frame));
    assertThat(publication.key()).isEqualTo(key(TENANT, "bound"));
    assertThat(publication.toResponse().rows()).containsExactly(row("name", "玩家甲"));
  }

  /** The stamp's version map is a fresh unmodifiable copy; writing through it fails closed. */
  @Test
  void stampVersionsAreDefensivelyCopiedAndUnmodifiable() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("stamp", List.of(row("p_name", "玩家甲")));
    PreviewCachePublication publication = chain.publish(TENANT, "stamp");
    assertThat(publication.stamp().versions())
        .containsEntry("dataset", 1L).containsEntry("route", 2L)
        .containsEntry("binding", 3L).containsEntry("connection", 4L);
    assertThatThrownBy(() -> publication.stamp().versions().put("route", 99L))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(publication.stamp().versions()).containsEntry("route", 2L); // untouched
  }

  /** Every projection is a fresh five-component container; the payload stays immutable. */
  @Test
  void toResponseProjectsFreshFiveComponentContainersEachCall() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("proj", List.of(row("p_name", "玩家甲")));
    PreviewCachePublication publication = chain.publish(TENANT, "proj");

    ReadResult first = publication.toResponse();
    ReadResult second = publication.toResponse();
    assertThat(first).isNotSameAs(second); // fresh containers per projection
    assertThat(first.fields()).isEqualTo(second.fields());
    assertThat(first.rows()).isEqualTo(second.rows());
    assertThat(first.truncated()).isEqualTo(second.truncated()).isFalse();
    assertThat(first.completeness()).isEqualTo(second.completeness()).isEqualTo("COMPLETE");
    assertThat(first.elapsedMs()).isEqualTo(second.elapsedMs()).isZero(); // historical 0 passed through
    assertThatThrownBy(() -> first.rows().get(0).put("name", "x"))
        .isInstanceOf(UnsupportedOperationException.class);

    Payload payload = publication.payload();
    assertThat(payload.rows()).isSameAs(payload.rows()); // frozen payload is a stable carrier
  }

  /** toString prints the kind and key digest only — never subject, request, policy content or rows. */
  @Test
  void toStringLeaksNoSubjectRequestPolicyOrDataContent() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("secret-subject-42", List.of(row("p_name", "绝密数据")));
    PreviewCachePublication publication = chain.publish(TENANT, "secret-subject-42");

    String text = publication.toString();
    assertThat(text).contains("STOREABLE");
    assertThat(text).doesNotContain("secret-subject-42");
    assertThat(text).doesNotContain("绝密数据");
    assertThat(text).doesNotContain("name");
  }

  /** Different subjects and tenants produce different keys — a foreign candidate cannot match. */
  @Test
  void differentSubjectOrTenantScopesProduceDifferentKeys() {
    PreviewCachePublication a = storeablePublication(TENANT, "scope-a");
    PreviewCachePublication b = storeablePublication(TENANT, "scope-b");
    PreviewCachePublication otherTenant = storeablePublication(2000L, "scope-a");
    assertThat(a.key()).isNotEqualTo(b.key());
    assertThat(a.key()).isNotEqualTo(otherTenant.key());
    assertThat(a.tenant()).isNotEqualTo(otherTenant.tenant());
  }

  /** O3 keeps the evidence binding but has no payload and refuses to project. */
  @Test
  void notShareablePublicationHasNoPayloadAndRefusesProjection() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("o3", List.of(row("p_name", new Object())));
    PreviewCachePublication publication = chain.publish(TENANT, "o3");
    assertThat(publication.kind()).isEqualTo(PreviewCacheValueCodec.OutcomeKind.NOT_SHAREABLE);
    assertThat(publication.hasPayload()).isFalse();
    assertThat(publication.storageEligible()).isFalse();
    assertThat(publication.payload()).isNull();
    assertThatThrownBy(publication::toResponse).isInstanceOf(IllegalStateException.class);
    // the evidence binding still exists and equals the frame's own material
    assertThat(publication.key()).isEqualTo(key(TENANT, "o3"));
    assertThat(publication.stamp().versions()).containsEntry("dataset", 1L);
  }

  private static Map<String, Object> row(String key, Object value) {
    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
    row.put(key, value);
    return row;
  }
}
