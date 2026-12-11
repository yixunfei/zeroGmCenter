package com.gmweb.web;

import com.gmweb.model.Mail;
import com.gmweb.service.MailDraftService;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.Map;

@RestController
@RequestMapping("/api/operations/mails/drafts")
public class MailDraftController {
  private final MailDraftService drafts;
  public MailDraftController(MailDraftService drafts) { this.drafts = drafts; }

  @PostMapping
  public ApiResponse<Mail> save(@RequestBody Map<String, Object> body, Principal principal) {
    return ApiResponse.ok(drafts.save(body, principal.getName()));
  }
}
