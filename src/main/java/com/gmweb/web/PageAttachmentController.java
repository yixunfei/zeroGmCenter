package com.gmweb.web;

import com.gmweb.service.PageAttachmentService;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/page-attachments")
public class PageAttachmentController {
  private final PageAttachmentService attachments;

  public PageAttachmentController(PageAttachmentService attachments) {
    this.attachments = attachments;
  }

  @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<ApiResponse<PageAttachmentService.Attachment>> upload(
      Authentication actor, @RequestParam("file") MultipartFile file) {
    return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(ApiResponse.ok(attachments.upload(actor, file)));
  }

  @GetMapping("/{id}/content")
  public ResponseEntity<byte[]> download(Authentication actor, @PathVariable UUID id) {
    return attachments.download(actor, id).map(PageAttachmentController::downloadResponse)
        .orElseGet(() -> ResponseEntity.notFound().build());
  }

  static ResponseEntity<byte[]> downloadResponse(PageAttachmentService.Download file) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
        .header(HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(file.filename(), StandardCharsets.UTF_8).build().toString())
        .header("X-Content-Type-Options", "nosniff").body(file.content());
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<Void> delete(Authentication actor, @PathVariable UUID id) {
    return attachments.delete(actor, id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
  }
}
