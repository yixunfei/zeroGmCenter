package com.gmweb.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.gmweb.service.GamePlayerAssets;
import com.gmweb.service.GamePlayerCommandReceipt;
import com.gmweb.service.GamePlayerLookup;
import com.gmweb.service.GamePlayerOperationHistory;
import com.gmweb.service.GameItemOptions;
import com.gmweb.service.PlayerItemGrantCommand;
import java.security.Principal;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/game-players")
public class GamePlayerController {
  private final GamePlayerLookup players;
  private final GamePlayerAssets assets;
  private final PlayerItemGrantCommand itemGrants;
  private final GamePlayerOperationHistory history;
  private final GamePlayerCommandReceipt receipts;

  public GamePlayerController(GamePlayerLookup players, GamePlayerAssets assets, PlayerItemGrantCommand itemGrants,
      GamePlayerOperationHistory history, GamePlayerCommandReceipt receipts) {
    this.players = players;
    this.assets = assets;
    this.itemGrants = itemGrants;
    this.history = history;
    this.receipts = receipts;
  }

  @GetMapping("/capabilities")
  public ApiResponse<Capabilities> capabilities() {
    var environment = players.environment();
    return ApiResponse.ok(new Capabilities(players.available(environment), assets.available(environment),
        history.available(environment)));
  }

  @GetMapping
  public ApiResponse<GamePlayerLookup.CharacterView> get(@RequestParam String characterId) {
    return ApiResponse.ok(players.read(characterId));
  }

  @GetMapping("/operations")
  public ApiResponse<GamePlayerOperationHistory.Page> operations(@RequestParam String characterId,
      @RequestParam(required = false) Long beforeId, @RequestParam(required = false) String kind,
      @RequestParam(required = false) String status) {
    return ApiResponse.ok(history.list(characterId, beforeId, kind, status));
  }

  @GetMapping("/command-receipt")
  public ResponseEntity<ApiResponse<GamePlayerCommandReceipt.Receipt>> commandReceipt(
      @RequestHeader("Idempotency-Key") String key, Principal actor) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipts.find(key, actor.getName())));
  }

  @GetMapping("/assets")
  public ApiResponse<GamePlayerAssets.AssetView> getAssets(@RequestParam String characterId) {
    return ApiResponse.ok(assets.read(characterId));
  }

  @PostMapping("/assets/balance-preview")
  public ResponseEntity<ApiResponse<GamePlayerAssets.BalancePreview>> previewBalance(@RequestBody JsonNode request) {
    var preview = assets.previewBalance(request.path("characterId").textValue(), request.path("currency").textValue(),
        request.path("direction").textValue(), request.path("amount").textValue());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(preview));
  }

  @GetMapping("/reward-items")
  public ApiResponse<List<GameItemOptions.GrantOption>> rewardItems(@RequestParam(defaultValue = "") String q) {
    return ApiResponse.ok(itemGrants.options(q));
  }

  public record Capabilities(boolean lookup, boolean assets, boolean history) {}
}
