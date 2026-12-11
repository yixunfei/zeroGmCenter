package com.gmweb.web;

import com.gmweb.service.RedeemCodeExportService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/operations/redeem-codes")
public class RedeemCodeExportController {
  private final RedeemCodeExportService codes;
  public RedeemCodeExportController(RedeemCodeExportService codes) { this.codes = codes; }

  @GetMapping("/stats")
  public ApiResponse<?> stats() { return ApiResponse.ok(codes.stats()); }

  @GetMapping("/export")
  public ResponseEntity<String> export(@RequestParam(required = false) String batch) {
    return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=redeem-codes.csv")
        .header("Content-Type", "text/csv; charset=UTF-8").body(codes.csv(codes.list(batch)));
  }
}
