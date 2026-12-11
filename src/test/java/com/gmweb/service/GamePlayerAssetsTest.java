package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.gmweb.model.FieldPolicy;
import com.gmweb.model.GameEnvironment;
import com.gmweb.repo.DecryptionGrantRepository;
import com.gmweb.repo.FieldPolicyRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

class GamePlayerAssetsTest {
  private static final Map<String, String> IDS =
      Map.of("tenantId", "1", "gameId", "5", "environmentId", "11", "characterId", "0009007199254740993");
  private static final GamePlayerReadReceipt OBSERVATION = new GamePlayerReadReceipt(
      GamePlayerReadReceipt.Source.GAME_ASSETS, Instant.EPOCH, "5", "11");

  @AfterEach void clear() {
    TenantContext.clear();
  }

  @Test void matchesEveryScopeAndPreservesExactQuantitiesWhileProjectingAllowedFields() {
    var result = GamePlayerAssets.parse(IDS, receipt(), OBSERVATION);
    assertThat(result.characterId()).isEqualTo("0009007199254740993");
    assertThat(result.balances()).containsExactly(Map.of("currency", "GOLD", "amount", "9007199254740993.000123"));
    assertThat(result.items()).containsExactly(Map.of("itemId", "00009", "name", "测试道具", "quantity", "9007199254740999"));
    assertThat(result.itemsTruncated()).isTrue();

    for (String identity : IDS.keySet()) {
      var wrong = receipt();
      wrong.put(identity, "9999");
      assertThatThrownBy(() -> GamePlayerAssets.parse(IDS, wrong, OBSERVATION)).isInstanceOf(OperationConflictException.class);
    }
  }

  @Test void rejectsLossyNumbersDuplicateKeysAndPartialPayloads() {
    var response = receipt();
    response.put("balances", List.of(Map.of("currency", "GOLD", "amount", 9_007_199_254_740_993L)));
    assertThatThrownBy(() -> GamePlayerAssets.parse(IDS, response, OBSERVATION)).isInstanceOf(OperationConflictException.class);
    response.put("balances", List.of(Map.of("currency", "GOLD", "amount", "1"), Map.of("currency", "GOLD", "amount", "2")));
    assertThatThrownBy(() -> GamePlayerAssets.parse(IDS, response, OBSERVATION)).isInstanceOf(OperationConflictException.class);
    response.put("found", false);
    assertThat(GamePlayerAssets.parse(IDS, response, OBSERVATION).balances()).isEmpty();
    response.put("found", true);
    response.put("balances", List.of());
    response.remove("itemsTruncated");
    assertThatThrownBy(() -> GamePlayerAssets.parse(IDS, response, OBSERVATION)).isInstanceOf(OperationConflictException.class);
  }

  @Test void rechecksBindingAndAuthorizationBeforeReturningAssetData() {
    TenantContext.set(1L);
    var players = mock(GamePlayerLookup.class);
    var policy = mock(FieldPolicyService.class);
    var prepared = mock(DynamicApiExecutionService.PreparedRead.class);
    var current = mock(DynamicApiExecutionService.PreparedRead.class);
    var environment = new GameEnvironment();
    environment.setId(11L);
    environment.setGameId(5L);
    environment.setPlayerAssetsBindingId(17L);
    when(players.environment()).thenReturn(environment);
    when(players.assetBinding(17L)).thenReturn(prepared, current);
    when(prepared.read(Map.copyOf(IDS))).thenReturn(Mono.just(receipt()));
    when(prepared.stamp()).thenReturn("bound");
    when(current.stamp()).thenReturn("replaced");
    var service = new GamePlayerAssets(players, policy);
    assertThatThrownBy(() -> service.read(IDS.get("characterId")))
        .isInstanceOf(OperationConflictException.class).hasMessageContaining("配置已变更");
    verifyNoInteractions(policy);

    clearInvocations(players, current, prepared);
    doThrow(new AccessDeniedException("no permission")).when(players).requirePermission("datasource:execute", environment);
    assertThatThrownBy(() -> service.read(IDS.get("characterId"))).isInstanceOf(AccessDeniedException.class);
    verify(players, never()).assetBinding(17L);
    verifyNoInteractions(prepared, current, policy);
  }

  @Test void previewsExactDecimalAmountsFromFreshAssetsAndFlagsOutOfRangeResults() {
    var binding = mock(DynamicApiExecutionService.PreparedRead.class);
    var service = previewService(binding, mock(FieldPolicyRepository.class));
    var maximum = receipt();
    maximum.put("balances", List.of(Map.of("currency", "GOLD", "amount", "9".repeat(38))));
    when(binding.read(Map.copyOf(IDS))).thenReturn(Mono.just(receipt()), Mono.just(receipt()), Mono.just(maximum));

    var addition = service.previewBalance(IDS.get("characterId"), "GOLD", "ADD", "0.000000000001");
    assertThat(addition.before()).isEqualTo("9007199254740993.000123");
    assertThat(addition.after()).isEqualTo("9007199254740993.000123000001");
    assertThat(addition.withinAssetRange()).isTrue();
    assertThat(addition.receipt().source()).isEqualTo(GamePlayerReadReceipt.Source.GAME_ASSETS);

    var debit = service.previewBalance(IDS.get("characterId"), "GOLD", "SUBTRACT", "9007199254740993.000124");
    assertThat(debit.after()).isEqualTo("-0.000001");
    assertThat(debit.withinAssetRange()).isFalse();
    var overflow = service.previewBalance(IDS.get("characterId"), "GOLD", "ADD", "1");
    assertThat(overflow.after()).isEqualTo("1" + "0".repeat(38));
    assertThat(overflow.withinAssetRange()).isFalse();
    verify(binding, times(3)).read(Map.copyOf(IDS));
  }

  @Test void refusesPreviewWhenFieldPoliciesDenyOrMaskFactsEvenIfChangedDuringTheRead() {
    var binding = mock(DynamicApiExecutionService.PreparedRead.class);
    var repository = mock(FieldPolicyRepository.class);
    var service = previewService(binding, repository);
    var hidden = new FieldPolicy();
    hidden.setViewPermission("players:read-sensitive");
    var masked = new FieldPolicy();
    masked.setMasked(true);
    masked.setMaskPattern("FULL");
    when(repository.findByTenantIdAndResourceKindAndFieldName(1L, "game_player_asset_balances", "currency"))
        .thenReturn(Optional.of(hidden));
    assertThatThrownBy(() -> service.previewBalance(IDS.get("characterId"), "GOLD", "ADD", "1"))
        .isInstanceOf(AccessDeniedException.class);
    verify(binding, never()).read(anyMap());

    when(repository.findByTenantIdAndResourceKindAndFieldName(1L, "game_player_asset_balances", "currency"))
        .thenReturn(Optional.empty());
    when(repository.findByTenantIdAndResourceKindAndFieldName(1L, "game_player_asset_balances", "amount"))
        .thenReturn(Optional.empty(), Optional.of(masked));
    when(binding.read(Map.copyOf(IDS))).thenReturn(Mono.just(receipt()));
    assertThatThrownBy(() -> service.previewBalance(IDS.get("characterId"), "GOLD", "ADD", "1"))
        .isInstanceOf(AccessDeniedException.class);
    verify(binding).read(Map.copyOf(IDS));

    var asset = service.read(IDS.get("characterId"));
    assertThat(asset.balances()).containsExactly(Map.of("currency", "GOLD", "amount", "[REDACTED]"));
    assertThat(asset.canPreviewBalance()).isFalse();
  }

  @Test void rejectsAmbiguousAmountsAndNeverGuessesACurrencyBalance() {
    var binding = mock(DynamicApiExecutionService.PreparedRead.class);
    var service = previewService(binding, mock(FieldPolicyRepository.class));
    for (String invalid : List.of("1e-12", "-1", "0.000", "0.0000000000001", "9".repeat(39))) {
      assertThatThrownBy(() -> service.previewBalance(IDS.get("characterId"), "GOLD", "ADD", invalid))
          .isInstanceOf(IllegalArgumentException.class);
    }
    verify(binding, never()).read(anyMap());
    when(binding.read(Map.copyOf(IDS))).thenReturn(Mono.just(receipt()));
    assertThatThrownBy(() -> service.previewBalance(IDS.get("characterId"), "gold", "ADD", "1"))
        .isInstanceOf(OperationConflictException.class).hasMessageContaining("没有该币种");
  }

  private static GamePlayerAssets previewService(DynamicApiExecutionService.PreparedRead binding, FieldPolicyRepository repository) {
    TenantContext.set(1L);
    var players = mock(GamePlayerLookup.class);
    var environment = new GameEnvironment();
    environment.setId(11L);
    environment.setGameId(5L);
    environment.setPlayerAssetsBindingId(17L);
    when(players.environment()).thenReturn(environment);
    when(players.assetBinding(17L)).thenReturn(binding);
    when(binding.stamp()).thenReturn("bound");
    return new GamePlayerAssets(players, new FieldPolicyService(repository, mock(DecryptionGrantRepository.class),
        mock(AuthorizationService.class), mock(ApplicationEventPublisher.class)));
  }

  private static Map<String, Object> receipt() {
    var value = new LinkedHashMap<String, Object>(IDS);
    value.put("tenantId", 1);
    value.put("found", true);
    value.put("itemsTruncated", true);
    value.put("balances", List.of(Map.of("currency", "GOLD", "amount", "9007199254740993.000123", "rawOwner", "private")));
    value.put("items", List.of(Map.of("itemId", "00009", "name", "测试道具", "quantity", "9007199254740999")));
    return value;
  }
}
