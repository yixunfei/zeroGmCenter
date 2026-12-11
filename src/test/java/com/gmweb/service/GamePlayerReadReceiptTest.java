package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.model.Game;
import com.gmweb.model.GameEnvironment;
import com.gmweb.repo.CommandDefinitionRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class GamePlayerReadReceiptTest {
  private static final long GAME = 9_007_199_254_740_993L;
  private static final long ENVIRONMENT = 9_007_199_254_740_995L;
  private static final String ROLE = "0009007199254740993";
  private static final Map<String, Object> ROLE_IDS = Map.of(
      "gameId", Long.toString(GAME), "environmentId", Long.toString(ENVIRONMENT), "characterId", ROLE);
  private final ScopeContextService scopes = mock(ScopeContextService.class);
  private final DynamicApiExecutionService api = mock(DynamicApiExecutionService.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final FieldPolicyService policies = mock(FieldPolicyService.class);
  private final GamePlayerLookup lookup = new GamePlayerLookup(scopes, api, authorization, policies,
      mock(CommandDefinitionRepository.class));
  private final GamePlayerAssets assets = new GamePlayerAssets(lookup, policies);
  private final DynamicApiExecutionService.PreparedRead profile = mock(DynamicApiExecutionService.PreparedRead.class);
  private final DynamicApiExecutionService.PreparedRead inventory = mock(DynamicApiExecutionService.PreparedRead.class);

  @BeforeEach void configure() {
    var environment = new GameEnvironment();
    environment.setGameId(GAME);
    environment.setId(ENVIRONMENT);
    environment.setPlayerLookupBindingId(17L);
    environment.setPlayerAssetsBindingId(18L);
    when(scopes.requireEnvironment(ENVIRONMENT)).thenReturn(environment);
    when(scopes.requireGame(GAME)).thenReturn(new Game());
    when(authorization.hasResourcePermission(any(), anyString(), eq(GAME), eq(ENVIRONMENT), isNull())).thenReturn(true);
    when(policies.directorySearchable("game_players", "characterId")).thenReturn(true);
    when(policies.directoryProjection(anyString(), anyList(), anyMap())).thenReturn(UnaryOperator.identity());
    when(policies.directoryView(eq("game_player_asset_balances"), anyList(), anyMap()))
        .thenReturn(mock(FieldPolicyService.DirectoryView.class));
    when(api.prepareReadBinding(17L, Set.of("gameId", "environmentId", "characterId"))).thenReturn(profile);
    when(api.preparePlayerAssets(18L)).thenReturn(inventory);
    when(profile.stamp()).thenReturn("profile-binding");
    when(inventory.stamp()).thenReturn("asset-binding");
  }

  @Test void validProfileAndAssetsReceiveIndependentPlatformReceipts() {
    var role = upstream(true);
    role.putAll(Map.of("onlineState", "ONLINE", "name", "查验角色", "accountState", "ACTIVE"));
    var asset = upstreamAssets(true);
    asset.putAll(Map.of("balances", List.of(), "items", List.of(), "itemsTruncated", false));
    when(profile.read(ROLE_IDS)).thenReturn(Mono.just(role));
    when(inventory.read(anyMap())).thenReturn(Mono.just(asset));
    try (var context = new BackgroundExecutionContext(1L, GAME, ENVIRONMENT, "reader")) {
      Instant beforeProfile = Instant.now();
      var character = lookup.read(ROLE);
      Instant afterProfile = Instant.now();
      var assetView = assets.read(ROLE);
      Instant afterAsset = Instant.now();
      assertThat(character.name()).isEqualTo("查验角色");
      assertThat(assetView.items()).isEmpty();
      receipt(character.receipt(), GamePlayerReadReceipt.Source.GAME_PROFILE, beforeProfile, afterProfile);
      receipt(assetView.receipt(), GamePlayerReadReceipt.Source.GAME_ASSETS, afterProfile, afterAsset);
    }
  }

  @Test void validAbsenceGetsReceiptsButWrongScopeIsRejected() {
    when(profile.read(ROLE_IDS)).thenReturn(Mono.just(upstream(false)));
    var wrongScope = upstreamAssets(false);
    wrongScope.put("environmentId", "99");
    when(inventory.read(anyMap())).thenReturn(Mono.just(upstreamAssets(false)), Mono.just(wrongScope));
    try (var context = new BackgroundExecutionContext(1L, GAME, ENVIRONMENT, "reader")) {
      Instant started = Instant.now();
      var character = lookup.read(ROLE);
      var asset = assets.read(ROLE);
      assertThat(character.found()).isFalse();
      assertThat(asset.found()).isFalse();
      receipt(character.receipt(), GamePlayerReadReceipt.Source.GAME_PROFILE, started, Instant.now());
      receipt(asset.receipt(), GamePlayerReadReceipt.Source.GAME_ASSETS, started, Instant.now());
      assertThatThrownBy(() -> assets.read(ROLE)).isInstanceOf(OperationConflictException.class);
    }
  }

  private static void receipt(GamePlayerReadReceipt receipt, GamePlayerReadReceipt.Source source,
      Instant after, Instant before) {
    assertThat(receipt.source()).isEqualTo(source);
    assertThat(receipt.gameId()).isEqualTo(Long.toString(GAME));
    assertThat(receipt.environmentId()).isEqualTo(Long.toString(ENVIRONMENT));
    assertThat(receipt.receivedAt()).isBetween(after, before);
  }

  private static Map<String, Object> upstream(boolean found) {
    var response = new LinkedHashMap<String, Object>(ROLE_IDS);
    response.put("found", found);
    response.put("receivedAt", "2000-01-01T00:00:00Z");
    response.put("source", "not-a-platform-source");
    return response;
  }

  private static Map<String, Object> upstreamAssets(boolean found) {
    var response = upstream(found);
    response.put("tenantId", "1");
    return response;
  }
}
