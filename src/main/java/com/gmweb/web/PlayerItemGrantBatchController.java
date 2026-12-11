package com.gmweb.web;

import com.gmweb.security.MfaStepUpPolicy;
import com.gmweb.service.PlayerItemGrantBatchService;
import com.gmweb.service.PlayerItemGrantBatchService.Confirmation;
import com.gmweb.service.PlayerItemGrantBatchService.Draft;
import com.gmweb.service.PlayerItemGrantBatchService.Preview;
import com.gmweb.service.PlayerItemGrantBatchService.Receipt;
import com.gmweb.service.PlayerItemGrantBatchService.View;
import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/game-players/item-grant-batches")
public class PlayerItemGrantBatchController {
  private final PlayerItemGrantBatchService batches;
  private final MfaStepUpPolicy mfa;

  public PlayerItemGrantBatchController(PlayerItemGrantBatchService batches, MfaStepUpPolicy mfa) {
    this.batches = batches;
    this.mfa = mfa;
  }

  @PostMapping("/preview")
  public ApiResponse<Preview> preview(@RequestBody Draft draft) {
    return ApiResponse.ok(batches.preview(draft));
  }

  @PostMapping
  public ResponseEntity<ApiResponse<View>> submit(@RequestBody Confirmation confirmation,
      @RequestHeader("Idempotency-Key") String key, Principal actor) {
    return ResponseEntity.accepted().body(ApiResponse.ok(batches.submit(confirmation, key, actor.getName())));
  }

  @GetMapping("/{id}")
  public ApiResponse<View> get(@PathVariable long id) {
    return ApiResponse.ok(batches.get(id));
  }

  @GetMapping("/receipt")
  public ResponseEntity<ApiResponse<Receipt>> receipt(@RequestHeader("Idempotency-Key") String key, Principal actor) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(batches.receipt(key, actor.getName())));
  }

  @PostMapping("/{id}/approve")
  public ApiResponse<View> approve(@PathVariable long id, @RequestBody(required = false) Reason input, Principal actor) {
    mfa.requireRecent();
    return ApiResponse.ok(batches.decide(id, true, input == null ? null : input.reason(), actor.getName()));
  }

  @PostMapping("/{id}/reject")
  public ApiResponse<View> reject(@PathVariable long id, @RequestBody(required = false) Reason input, Principal actor) {
    return ApiResponse.ok(batches.decide(id, false, input == null ? null : input.reason(), actor.getName()));
  }

  @PostMapping("/{id}/targets/{taskId}/retry/preview")
  public ApiResponse<Confirmation> previewRetry(@PathVariable long id, @PathVariable long taskId, @RequestBody Reason input) {
    return ApiResponse.ok(batches.previewRetry(id, taskId, input.reason()));
  }

  @PostMapping("/{id}/targets/{taskId}/retry")
  public ResponseEntity<ApiResponse<View>> retry(@PathVariable long id, @PathVariable long taskId,
      @RequestBody Confirmation confirmation, Principal actor) {
    return ResponseEntity.accepted().body(ApiResponse.ok(batches.submitRetry(id, taskId, confirmation, actor.getName())));
  }

  public record Reason(String reason) {}
}
