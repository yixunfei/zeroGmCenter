package com.gmweb.web;

import com.gmweb.model.ExportJob;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.ExportJobService;
import com.gmweb.service.LegacyExportDownloadReadService.Content;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.*;

/** Asynchronous export API with approval, expiry and download audit (roadmap 4.3/4.8). */
@RestController
@RequestMapping("/api/exports")
public class ExportController {
  private final ExportJobService exports;
  private final AuthorizationService authorization;
  private final LegacyExportDownloadHttpAdapter downloadHttp;

  public ExportController(
      ExportJobService exports,
      AuthorizationService authorization,
      LegacyExportDownloadHttpAdapter downloadHttp) {
    this.exports = exports;
    this.authorization = authorization;
    this.downloadHttp = downloadHttp;
  }

  private void require(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) {
    return principal == null ? "system" : principal.getName();
  }

  @GetMapping
  public ApiResponse<List<ExportJob>> list() {
    require("export:download");
    return ApiResponse.ok(exports.list());
  }

  @GetMapping("/{id}")
  public ApiResponse<ExportJob> get(@PathVariable long id) {
    require("export:download");
    return ApiResponse.ok(exports.get(id));
  }

  /** Requests an export. Large exports return PENDING_APPROVAL instead of running. */
  @PostMapping
  public ResponseEntity<ApiResponse<ExportJob>> request(@RequestBody Map<String, Object> body, Principal principal) {
    require("export:request");
    String queryKey = Objects.toString(body.get("queryKey"), null);
    @SuppressWarnings("unchecked")
    Map<String, Object> query = body.get("query") instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
    ExportJob job = exports.request(queryKey, query, Objects.toString(body.get("format"), "CSV"), actor(principal));
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(job));
  }

  @PostMapping("/{id}/approve")
  public ApiResponse<ExportJob> approve(@PathVariable long id, Principal principal) {
    require("export:approve");
    return ApiResponse.ok(exports.approve(id, true, actor(principal)));
  }

  @PostMapping("/{id}/reject")
  public ApiResponse<ExportJob> reject(@PathVariable long id, Principal principal) {
    require("export:approve");
    return ApiResponse.ok(exports.approve(id, false, actor(principal)));
  }

  /**
   * Authenticated bulk download. Format and bytes come from the same reviewed result; the job is
   * never pre-fetched here, so no metadata can be mixed with a later state.
   */
  @GetMapping("/{id}/content")
  public ResponseEntity<byte[]> content(@PathVariable long id) {
    require("export:download");
    Content content = downloadHttp.downloadById(id);
    String format = content.format().toLowerCase(Locale.ROOT);
    return ResponseEntity.ok()
        .header("Content-Type", contentType(format))
        .header("Content-Disposition", "attachment; filename=\"export-" + id + "." + format + "\"")
        .body(content.copyBytes());
  }

  /**
   * Token-based download used by a signed link; the token expires. The existing observable
   * UTF-8 bytes to String to bytes conversion is kept for this entrypoint only.
   */
  @GetMapping("/download")
  public ResponseEntity<byte[]> download(@RequestParam String token) {
    require("export:download");
    Content content = downloadHttp.downloadByToken(token);
    String format = content.format().toLowerCase(Locale.ROOT);
    byte[] body = new String(content.copyBytes(), StandardCharsets.UTF_8)
        .getBytes(StandardCharsets.UTF_8);
    return ResponseEntity.ok()
        .header("Content-Type", contentType(format))
        .header("Content-Disposition", "attachment; filename=\"export." + format + "\"")
        .body(body);
  }

  private static String contentType(String format) {
    return "json".equals(format) ? "application/json" : "text/csv; charset=UTF-8";
  }
}
