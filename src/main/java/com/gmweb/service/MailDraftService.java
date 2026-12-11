package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Mail;
import com.gmweb.repo.MailRepository;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.Map;

@Service
public class MailDraftService {
  private final MailRepository mails;
  private final OperationsService operations;
  private final ObjectMapper mapper;
  private final AuditService audit;

  public MailDraftService(MailRepository mails, OperationsService operations, ObjectMapper mapper, AuditService audit) {
    this.mails = mails;
    this.operations = operations;
    this.mapper = mapper;
    this.audit = audit;
  }

  @Transactional
  public Mail save(Map<String, Object> body, String actor) {
    OperationPreview preview = operations.preview("mails", body);
    if (!preview.valid()) throw new IllegalArgumentException(String.join("; ", preview.errors()));
    Mail mail = new Mail();
    mail.setTenantId(TenantContext.require());
    mail.setTitle(String.valueOf(body.get("title")));
    mail.setContent(String.valueOf(preview.normalizedBody().getOrDefault("content", "")));
    mail.setTargetScope(String.valueOf(preview.normalizedBody().get("targetScope")));
    mail.setTimezone(String.valueOf(preview.normalizedBody().get("timezone")));
    if (preview.normalizedBody().get("scheduledAt") instanceof String scheduled)
      mail.setScheduledAt(Instant.parse(scheduled));
    try {
      mail.setRequestPayload(mapper.writeValueAsString(body));
    } catch (JsonProcessingException ex) {
      throw new IllegalArgumentException("Invalid mail draft", ex);
    }
    Mail saved = mails.save(mail);
    audit.record(actor, "MAIL_DRAFT_SAVED", String.valueOf(saved.getId()), "draft saved");
    return saved;
  }
}
