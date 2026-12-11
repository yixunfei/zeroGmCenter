package com.gmweb.service;

import static com.gmweb.service.LegacyExportDownloadPolicyException.Reason.DOWNLOAD_DEFINITION_INVALID;
import static com.gmweb.service.LegacyExportDownloadPolicyException.Reason.DOWNLOAD_REGENERATION_REQUIRED;
import static com.gmweb.service.LegacyExportDownloadPolicyException.Reason.DOWNLOAD_REVALIDATION_DENIED;

import com.gmweb.service.LegacyExportDownloadFactsService.VerifiedFacts;
import com.gmweb.security.TenantContext;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Current-definition and current-field review for one legacy export artifact: P steps 3-4 of the
 * approved download design.
 *
 * <p>Passing proves only that, at the moment of the call, the definition captured into the facts is
 * still the one this tenant resolves, that the captured scope is still admitted, that the caller
 * holds VIEW on every currently selected field and EXPORT on every captured column, and that the
 * captured column rules are still compatible with the current ones under the approved B0/A-allow
 * matrix. It is not authentication of a download right, not subject scope coverage and not a
 * download permission; the tenant and identity are only checked for consistency with the explicit
 * arguments.
 *
 * <p>The method is read-only, joins any caller transaction and caches nothing. It runs no business
 * query, reads no object, writes no job/facts row, counts nothing and audits nothing. The three
 * reads (definition, field policies, plan) are independent, so this owner promises no cross-table
 * instantaneous snapshot.
 */
@Service
public class LegacyExportDownloadPolicyService {
  private final QueryEngineService queries;
  private final FieldPolicyService fieldPolicies;
  private final LegacyExportProjection projection;

  public LegacyExportDownloadPolicyService(
      QueryEngineService queries,
      FieldPolicyService fieldPolicies,
      LegacyExportProjection projection) {
    this.queries = queries;
    this.fieldPolicies = fieldPolicies;
    this.projection = projection;
  }

  /** Reviews the current definition, scope, field permissions and rendering rules once. */
  @Transactional(readOnly = true)
  public void review(long tenantId, VerifiedFacts verified) {
    LegacyExportArtifactFacts facts = requireSameTenant(tenantId, verified);
    ResolvedDefinition current = currentDefinition(facts);
    requireSameIdentity(facts, current);
    requireArtifactScope(facts, current);
    List<String> selected = currentFields(current);
    requireViewable(current, selected);
    requireCapturedColumnsSelected(facts, selected);
    requireExportable(current, facts);
    requireCompatibleRendering(facts, current);
  }

  /**
   * The explicit tenant, the request context and the facts must be the same tenant, and the caller
   * must be an authenticated non-anonymous principal. A missing context is a rejection, not an
   * error: this owner never substitutes a tenant or an actor of its own.
   */
  private static LegacyExportArtifactFacts requireSameTenant(long tenantId, VerifiedFacts verified) {
    if (verified == null || tenantId <= 0) throw denied();
    LegacyExportArtifactFacts facts = verified.facts();
    Long context = TenantContext.get();
    if (context == null || context != tenantId || facts.identity().tenantId() != tenantId)
      throw denied();
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken) throw denied();
    return facts;
  }

  /** One lookup by the captured query key; every later step consumes the returned value. */
  private ResolvedDefinition currentDefinition(LegacyExportArtifactFacts facts) {
    return queries
        .resolveForExportIfPresent(facts.identity().queryKey())
        .orElseThrow(LegacyExportDownloadPolicyService::denied);
  }

  /**
   * The definition the artifact was generated from must still be the one this tenant resolves: same
   * row, same tenant, same key, published, exportable, and the same normalized source identity. A
   * version or spec digest change alone is not an identity change.
   */
  private void requireSameIdentity(
      LegacyExportArtifactFacts facts, ResolvedDefinition current) {
    LegacyExportArtifactFacts.Definition captured = facts.definition();
    if (current.id() != captured.id()
        || current.tenantId() != captured.tenantId()
        || !current.queryKey().equals(facts.identity().queryKey())
        || !current.exportAllowed()
        || current.sourceKind() != captured.sourceKind()
        || !Objects.equals(current.sourceRef(), captured.sourceRef())) throw denied();
    requirePublished(current);
  }

  private void requirePublished(ResolvedDefinition current) {
    try {
      queries.assertPublished(current);
    } catch (IllegalStateException unpublished) {
      // assertPublished is the single published predicate; its only rejection is this one.
      throw denied();
    }
  }

  /** The captured artifact scope, never a request header or the caller's game context. */
  private static void requireArtifactScope(
      LegacyExportArtifactFacts facts, ResolvedDefinition current) {
    if (!current.scopeAllowlist().permits(facts.scope().scope())) throw denied();
  }

  /**
   * One parse of the captured value. {@code selectedFields} only reads the frozen JSON, the source
   * registry and the datasource field list, so an {@link IllegalArgumentException} here means the
   * current definition cannot be interpreted; a store failure stays a store failure.
   */
  private List<String> currentFields(ResolvedDefinition current) {
    try {
      return queries.selectedFields(current);
    } catch (IllegalArgumentException unreadable) {
      // The message deliberately carries no field name or definition value.
      throw new LegacyExportDownloadPolicyException(DOWNLOAD_DEFINITION_INVALID);
    }
  }

  /**
   * VIEW on every currently selected field, including columns the artifact does not contain.
   *
   * <p>This is the same predicate as {@code QueryEngineService.assertFieldsViewable}, inlined for
   * two reasons: the field set is parsed once for the subset check below, and the generation
   * variant puts the field name into its exception message, which the public rejection must not
   * carry.
   */
  private void requireViewable(ResolvedDefinition current, List<String> selected) {
    for (String field : selected) {
      if (!fieldPolicies.decide(current.sourceRef(), field, FieldPolicyService.Action.VIEW).allowed())
        throw denied();
    }
  }

  /** No captured column may silently disappear from the current field set. */
  private static void requireCapturedColumnsSelected(
      LegacyExportArtifactFacts facts, List<String> selected) {
    Set<String> current = Set.copyOf(selected);
    for (String column : facts.projection().columns()) {
      if (!current.contains(column)) throw denied();
    }
  }

  /** EXPORT permission for every captured column; the mask decision is not taken from here. */
  private void requireExportable(ResolvedDefinition current, LegacyExportArtifactFacts facts) {
    for (String column : facts.projection().columns()) {
      if (!fieldPolicies
          .decide(current.sourceRef(), column, FieldPolicyService.Action.EXPORT)
          .allowed()) throw denied();
    }
  }

  /**
   * One plan capture for the captured columns, then a pure comparison. A plan read failure is a
   * store failure and propagates; it is never treated as "no rule".
   */
  private void requireCompatibleRendering(
      LegacyExportArtifactFacts facts, ResolvedDefinition current) {
    ExportProjectionPlan now = projection.plan(current.sourceRef(), facts.projection().columns());
    requireCompatible(facts.projection().rules(), now.rules());
  }

  /**
   * Pure rule comparison: no I/O, no context, no plan digest. Column identity and order must match;
   * CLEAR against MASKED needs regeneration, two MASKED rules need the same pattern (FULL has no
   * exception), and a MASKED artifact against a CLEAR rule stays downloadable with its old bytes.
   */
  static void requireCompatible(List<ExportColumnRule> captured, List<ExportColumnRule> now) {
    if (captured.size() != now.size()) throw regeneration();
    for (int index = 0; index < captured.size(); index++) {
      ExportColumnRule before = captured.get(index);
      ExportColumnRule after = now.get(index);
      if (!before.field().equals(after.field())) throw regeneration();
      boolean wasMasked = ExportColumnRule.MASKED.equals(before.effect());
      boolean isMasked = ExportColumnRule.MASKED.equals(after.effect());
      if (wasMasked) {
        if (isMasked && !before.pattern().equals(after.pattern())) throw regeneration();
      } else if (isMasked) {
        throw regeneration();
      }
    }
  }

  private static LegacyExportDownloadPolicyException denied() {
    return new LegacyExportDownloadPolicyException(DOWNLOAD_REVALIDATION_DENIED);
  }

  private static LegacyExportDownloadPolicyException regeneration() {
    return new LegacyExportDownloadPolicyException(DOWNLOAD_REGENERATION_REQUIRED);
  }
}
