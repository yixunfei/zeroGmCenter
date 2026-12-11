package com.gmweb.service;

import com.gmweb.model.GameEnvironment;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/** Reads bounded, scope-checked balance and inventory snapshots from a dedicated game API. */
@Service
public class GamePlayerAssets {
  private static final Pattern AMOUNT = Pattern.compile("[0-9]{1,38}(\\.[0-9]{1,12})?");
  private static final Pattern QUANTITY = Pattern.compile("[0-9]{1,38}");
  private static final List<String> BALANCE_FIELDS = List.of("currency", "amount");
  private static final List<String> ITEM_FIELDS = List.of("itemId", "name", "quantity");
  private final GamePlayerLookup players;
  private final FieldPolicyService policies;

  public GamePlayerAssets(GamePlayerLookup players, FieldPolicyService policies) {
    this.players = players;
    this.policies = policies;
  }

  public boolean available(GameEnvironment environment) {
    return environment.getPlayerAssetsBindingId() != null && players.hasPermission("datasource:execute", environment);
  }

  public AssetView read(String characterId) {
    AssetView snapshot = snapshot(characterId, false);
    if (!snapshot.found()) return snapshot;
    var balances = balanceView();
    var items = policies.directoryProjection("game_player_asset_items", ITEM_FIELDS, Map.of());
    return new AssetView(characterId, true, snapshot.balances().stream().map(balances).toList(),
        snapshot.items().stream().map(items).toList(), snapshot.itemsTruncated(), snapshot.receipt(),
        !snapshot.balances().isEmpty() && balances.permitsUnmaskedValues());
  }

  public BalancePreview previewBalance(String characterId, String currency, String direction, String amount) {
    if (!validText(currency, 40)) throw new IllegalArgumentException("请选择有效币种");
    if (!"ADD".equals(direction) && !"SUBTRACT".equals(direction)) throw new IllegalArgumentException("请选择调整方向");
    if (amount == null || !AMOUNT.matcher(amount).matches()) throw new IllegalArgumentException("请输入有效的十进制金额");
    BigDecimal change = new BigDecimal(amount);
    if (change.signum() == 0) throw new IllegalArgumentException("调整金额须大于零");

    AssetView snapshot = snapshot(characterId, true);
    String before = snapshot.balances().stream().filter(row -> currency.equals(row.get("currency")))
        .map(row -> (String) row.get("amount")).findFirst()
        .orElseThrow(() -> new OperationConflictException("当前资产回执中没有该币种的余额，请刷新资产"));
    BigDecimal balance = new BigDecimal(before);
    String after = ("ADD".equals(direction) ? balance.add(change) : balance.subtract(change)).toPlainString();
    return new BalancePreview(characterId, currency, direction, before, amount, after,
        AMOUNT.matcher(after).matches(), snapshot.receipt());
  }

  private AssetView snapshot(String characterId, boolean requireUnmaskedBalance) {
    GameEnvironment environment = players.environment();
    requireRead(environment, requireUnmaskedBalance);
    GamePlayerLookup.validateCharacterId(characterId);
    Long binding = environment.getPlayerAssetsBindingId();
    if (binding == null) throw new IllegalArgumentException("当前环境尚未配置角色资产");
    var request = players.assetBinding(binding);
    var ids = Map.of("tenantId", Long.toString(TenantContext.require()), "gameId", environment.getGameId().toString(),
        "environmentId", environment.getId().toString(), "characterId", characterId);
    Map<?, ?> receipt;
    try {
      receipt = request.read(Map.copyOf(ids)).block(Duration.ofSeconds(6));
    } catch (RuntimeException unavailable) {
      throw new OperationConflictException("远端角色资产查询失败，请重试");
    }
    Instant receivedAt = Instant.now();
    GameEnvironment current = players.environment();
    requireRead(current, requireUnmaskedBalance);
    if (current.getVersion() != environment.getVersion() || !Objects.equals(binding, current.getPlayerAssetsBindingId())
        || !request.stamp().equals(currentStamp(binding)))
      throw new OperationConflictException("角色资产配置已变更，请重新查询");
    var observation = new GamePlayerReadReceipt(GamePlayerReadReceipt.Source.GAME_ASSETS, receivedAt,
        current.getGameId().toString(), current.getId().toString());
    return parse(ids, receipt, observation);
  }

  private void requireRead(GameEnvironment environment, boolean requireUnmaskedBalance) {
    players.requireRead(environment);
    players.requirePermission("datasource:execute", environment);
    if (requireUnmaskedBalance && !balanceView().permitsUnmaskedValues())
      throw new AccessDeniedException("余额预览需要查看完整币种和金额的权限");
  }

  private FieldPolicyService.DirectoryView balanceView() {
    return policies.directoryView("game_player_asset_balances", BALANCE_FIELDS, Map.of());
  }

  private String currentStamp(long binding) {
    try {
      return players.assetBinding(binding).stamp();
    } catch (IllegalArgumentException changed) {
      return null;
    }
  }

  static AssetView parse(Map<String, String> ids, Map<?, ?> receipt, GamePlayerReadReceipt observation) {
    if (receipt == null || !(receipt.get("found") instanceof Boolean found) || !matched(ids, receipt))
      throw new OperationConflictException("远端角色资产回执与请求不匹配");
    String character = ids.get("characterId");
    if (!found) return new AssetView(character, false, List.of(), List.of(), false, observation, false);
    if (!(receipt.get("itemsTruncated") instanceof Boolean truncated)) throw invalidAssets();
    return new AssetView(character, true, readRows(receipt.get("balances"), false),
        readRows(receipt.get("items"), true), truncated, observation, false);
  }

  private static boolean matched(Map<String, String> ids, Map<?, ?> receipt) {
    if (!ids.get("characterId").equals(receipt.get("characterId"))) return false;
    for (String field : List.of("tenantId", "gameId", "environmentId")) {
      if (!ids.get(field).equals(Objects.toString(receipt.get(field), ""))) return false;
    }
    return true;
  }

  private static List<Map<String, Object>> readRows(Object value, boolean items) {
    if (!(value instanceof List<?> rows) || rows.size() > (items ? 200 : 64)) throw invalidAssets();
    var result = new ArrayList<Map<String, Object>>();
    var keys = new HashSet<String>();
    String keyField = items ? "itemId" : "currency";
    String valueField = items ? "quantity" : "amount";
    Pattern pattern = items ? QUANTITY : AMOUNT;
    for (Object row : rows) {
      if (!(row instanceof Map<?, ?> entry)) throw invalidAssets();
      String key = text(entry.get(keyField), items ? 100 : 40);
      if (!keys.add(key)) throw invalidAssets();
      if (!(entry.get(valueField) instanceof String amount) || !pattern.matcher(amount).matches()) throw invalidAssets();
      result.add(items ? Map.of(keyField, key, valueField, amount, "name", text(entry.get("name"), 120))
          : Map.of(keyField, key, valueField, amount));
    }
    return List.copyOf(result);
  }

  private static String text(Object value, int limit) {
    if (!(value instanceof String text) || !validText(text, limit)) throw invalidAssets();
    return text;
  }

  private static boolean validText(String value, int limit) {
    return value != null && !value.isBlank() && value.length() <= limit && value.chars().noneMatch(Character::isISOControl);
  }

  private static OperationConflictException invalidAssets() {
    return new OperationConflictException("远端角色资产回执缺少有效余额或物品记录");
  }

  public record AssetView(String characterId, boolean found, List<Map<String, Object>> balances,
      List<Map<String, Object>> items, boolean itemsTruncated, GamePlayerReadReceipt receipt, boolean canPreviewBalance) {}

  public record BalancePreview(String characterId, String currency, String direction, String before, String amount,
      String after, boolean withinAssetRange, GamePlayerReadReceipt receipt) {}
}
