package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.InMemoryCacheStore;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.repo.SavedViewRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Pure value-contract checks for the definition-binding slice; no Spring context. */
class LegacyDefinitionValueTest {
  private final QueryDefinitionRepository definitions = mock(QueryDefinitionRepository.class);
  private final FieldPolicyService policies = mock(FieldPolicyService.class);
  private final DataSourceQueryService external = mock(DataSourceQueryService.class);
  private QueryEngineService engine;

  @BeforeEach
  void setup() {
    TenantContext.set(2L);
    TenantContext.setActor("alice");
    when(policies.decide(any(), any(), any()))
        .thenReturn(new FieldPolicyService.Decision(true, false, null, null));
    engine =
        new QueryEngineService(
            definitions,
            mock(SavedViewRepository.class),
            new QuerySourceRegistry(),
            policies,
            mock(AuthorizationService.class),
            new InMemoryCacheStore(),
            mock(MetricsService.class),
            new ObjectMapper(),
            1000,
            30,
            10,
            5000,
            external);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void allowlistKeepsCsvSemantics() {
    LegacyDefinitionScopeAllowlist unrestricted =
        new LegacyDefinitionScopeAllowlist(null, " ", "");
    assertThat(unrestricted.permits(new LegacyArtifactScope(null, null, null))).isTrue();

    LegacyDefinitionScopeAllowlist games =
        new LegacyDefinitionScopeAllowlist(" 010 , 20 ", null, null);
    assertThat(games.permits(new LegacyArtifactScope(20L, null, null))).isTrue();
    assertThat(games.permits(new LegacyArtifactScope(10L, null, null))).isFalse();
    assertThat(games.permits(new LegacyArtifactScope(null, null, null))).isFalse();

    LegacyDefinitionScopeAllowlist zones = new LegacyDefinitionScopeAllowlist(null, null, "7");
    assertThat(zones.permits(new LegacyArtifactScope(99L, 99L, 7L))).isTrue();
    assertThat(zones.permits(new LegacyArtifactScope(99L, 99L, 8L))).isFalse();
  }

  @Test
  void sourceKindKeepsExternalDispatchAndRejectsNull() {
    assertThat(QuerySourceKind.parse("sql_readonly")).isEqualTo(QuerySourceKind.SQL_READONLY);
    assertThat(QuerySourceKind.parse("HTTP_JSON")).isEqualTo(QuerySourceKind.HTTP_JSON);
    assertThat(QuerySourceKind.parse("JPA")).isEqualTo(QuerySourceKind.JPA);
    assertThat(QuerySourceKind.parse("jpa")).isEqualTo(QuerySourceKind.JPA);
    assertThat(QuerySourceKind.parse("")).isEqualTo(QuerySourceKind.JPA);
    assertThat(QuerySourceKind.parse("LEGACY")).isEqualTo(QuerySourceKind.JPA);
    assertThatThrownBy(() -> QuerySourceKind.parse(null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void resolvedDefinitionIsAnImmutableCopyHashedFromOriginalBytes() {
    QueryDefinition entity = definition("binding", 1L, "JPA", "audit-logs", "{\"fields\":[\"action\"]}");
    ResolvedDefinition first = ResolvedDefinition.of(entity);

    assertThat(first.specSha256()).isEqualTo(sha256("{\"fields\":[\"action\"]}"));

    entity.setDefinitionJson("{\"fields\":[\"operator\"]}");
    entity.setSourceRef("players");
    entity.setSourceKind("SQL_READONLY");
    entity.setAllowedGameIds("10");
    entity.setStatus("DRAFT");

    assertThat(first.definitionJson()).isEqualTo("{\"fields\":[\"action\"]}");
    assertThat(first.sourceRef()).isEqualTo("audit-logs");
    assertThat(first.sourceKind()).isEqualTo(QuerySourceKind.JPA);
    assertThat(first.allowedGameIds()).isNull();
    assertThat(first.status()).isEqualTo("PUBLISHED");

    ResolvedDefinition second = ResolvedDefinition.of(entity);
    assertThat(second.definitionJson()).isEqualTo("{\"fields\":[\"operator\"]}");
    assertThat(second.sourceRef()).isEqualTo("players");
    assertThat(second.sourceKind()).isEqualTo(QuerySourceKind.SQL_READONLY);
    assertThat(second.specSha256()).isNotEqualTo(first.specSha256());
  }

  @Test
  void selectedFieldsUsesCapturedValueForJpaAndExternal() {
    ResolvedDefinition jpa =
        ResolvedDefinition.of(
            definition("jpa", 2L, "JPA", "audit-logs", "{\"fields\":[\"action\"]}"));
    assertThat(engine.selectedFields(jpa)).containsExactly("action");

    ResolvedDefinition http =
        ResolvedDefinition.of(
            definition("http", 2L, "HTTP_JSON", "42", "{\"fields\":[\"id\"]}"));
    when(external.selectedFields(any(ExternalQueryInput.class))).thenReturn(List.of("id"));

    assertThat(engine.selectedFields(http)).containsExactly("id");

    ArgumentCaptor<ExternalQueryInput> input = ArgumentCaptor.forClass(ExternalQueryInput.class);
    verify(external).selectedFields(input.capture());
    assertThat(input.getValue().sourceKind()).isEqualTo(QuerySourceKind.HTTP_JSON);
    assertThat(input.getValue().sourceRef()).isEqualTo("42");
    assertThat(input.getValue().definitionJson()).isEqualTo("{\"fields\":[\"id\"]}");
  }

  @Test
  void runResolvedRejectsForeignTenantBeforeAnyDispatch() {
    ResolvedDefinition value =
        ResolvedDefinition.of(
            definition("tenant", 2L, "HTTP_JSON", "42", "{\"fields\":[\"id\"]}"));

    assertThatThrownBy(
            () ->
                engine.runResolved(
                    value, 99L, new LegacyArtifactScope(null, null, null), Map.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tenant");
    verifyNoInteractions(external);
  }

  @Test
  void runResolvedRejectsUnpublishedAndOutOfScopeBeforeDispatch() {
    QueryDefinition draft =
        definition("draft", 2L, "HTTP_JSON", "42", "{\"fields\":[\"id\"]}");
    draft.setStatus("DRAFT");
    assertThatThrownBy(
            () ->
                engine.runResolved(
                    ResolvedDefinition.of(draft),
                    2L,
                    new LegacyArtifactScope(null, null, null),
                    Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not published");

    QueryDefinition scoped =
        definition("scoped", 2L, "HTTP_JSON", "42", "{\"fields\":[\"id\"]}");
    scoped.setAllowedGameIds("10");
    assertThatThrownBy(
            () ->
                engine.runResolved(
                    ResolvedDefinition.of(scoped),
                    2L,
                    new LegacyArtifactScope(20L, null, null),
                    Map.of()))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessageContaining("scope");
    verifyNoInteractions(external);
  }

  @Test
  void runResolvedReturnsReceiptWithTheSameCapturedValue() {
    ResolvedDefinition value =
        ResolvedDefinition.of(
            definition("receipt", 2L, "SQL_READONLY", "42", "{\"fields\":[\"id\"]}"));
    QueryEngineService.QueryPage page =
        new QueryEngineService.QueryPage(
            List.of("id"), List.of(Map.of("id", 1)), 1, 0, 20, List.of(), false);
    when(external.run(any(ExternalQueryInput.class), any())).thenReturn(page);

    ResolvedQueryPage receipt =
        engine.runResolved(value, 2L, new LegacyArtifactScope(null, null, null), Map.of());

    assertThat(receipt.definition()).isSameAs(value);
    assertThat(receipt.page()).isSameAs(page);
    ArgumentCaptor<ExternalQueryInput> input = ArgumentCaptor.forClass(ExternalQueryInput.class);
    verify(external).run(input.capture(), any());
    assertThat(input.getValue().definitionJson()).isEqualTo("{\"fields\":[\"id\"]}");
  }

  @Test
  void assertReadableKeepsScopeAndViewRejectionsForInteractiveEntry() {
    QueryDefinition definition =
        definition("interactive", 2L, "JPA", "audit-logs", "{\"fields\":[\"action\"]}");
    engine.assertReadable(definition);

    QueryDefinition scoped =
        definition("interactive", 2L, "JPA", "audit-logs", "{\"fields\":[\"action\"]}");
    scoped.setAllowedGameIds("10");
    TenantContext.setGame(20L);
    assertThatThrownBy(() -> engine.assertReadable(scoped))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessageContaining("scope");

    TenantContext.setGame(null);
    when(policies.decide("audit-logs", "action", FieldPolicyService.Action.VIEW))
        .thenReturn(new FieldPolicyService.Decision(false, false, null, null));
    assertThatThrownBy(() -> engine.assertReadable(definition))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class)
        .hasMessageContaining("Field is not readable: action");
  }

  private static QueryDefinition definition(
      String key, long tenant, String kind, String ref, String spec) {
    QueryDefinition entity = new QueryDefinition();
    entity.setId(10L);
    entity.setTenantId(tenant);
    entity.setQueryKey(key);
    entity.setSourceKind(kind);
    entity.setSourceRef(ref);
    entity.setDefinitionJson(spec);
    entity.setStatus("PUBLISHED");
    entity.setExportAllowed(true);
    return entity;
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
