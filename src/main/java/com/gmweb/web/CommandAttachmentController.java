package com.gmweb.web;

import com.gmweb.service.CommandTaskAttachments;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/commands/{id}/attachments")
public class CommandAttachmentController {
  private final CommandTaskAttachments attachments;

  public CommandAttachmentController(CommandTaskAttachments attachments) {
    this.attachments = attachments;
  }

  @GetMapping
  public ResponseEntity<ApiResponse<List<CommandTaskAttachments.Entry>>> list(@PathVariable long id) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(attachments.list(id)));
  }

  @GetMapping("/{field}/content")
  public ResponseEntity<byte[]> download(@PathVariable long id, @PathVariable String field) {
    return attachments.download(id, field).map(PageAttachmentController::downloadResponse)
        .orElseGet(() -> ResponseEntity.notFound().build());
  }
}
