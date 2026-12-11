package com.gmweb.support;

import com.gmweb.web.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/support-tickets/{id}/evidence")
public class SupportEvidenceController {
  private final SupportTicketEvidence evidence;
  private final SupportTicketRequests requests;

  public SupportEvidenceController(SupportTicketEvidence evidence, SupportTicketRequests requests) {
    this.evidence = evidence; this.requests = requests;
  }

  @GetMapping
  public ResponseEntity<?> list(@PathVariable String id, @RequestParam(defaultValue = "0") String after,
      @RequestParam(defaultValue = "20") int size) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(evidence.list(id, after, size)));
  }

  @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<?> upload(@PathVariable String id, HttpServletRequest request, @RequestHeader("Idempotency-Key") String key) {
    var upload = requests.evidence(request);
    return ResponseEntity.status(201).cacheControl(CacheControl.noStore())
        .body(ApiResponse.ok(evidence.upload(id, upload.form(), upload.file(), key)));
  }

  @GetMapping("/{evidenceId}/content")
  public ResponseEntity<byte[]> download(@PathVariable String id, @PathVariable String evidenceId) {
    return evidence.download(id, evidenceId).map(file -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(file.content().length)
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.filename(), StandardCharsets.UTF_8).build().toString())
        .header("X-Content-Type-Options", "nosniff").header("X-Content-SHA256", file.sha256()).body(file.content()))
        .orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
  }
}
