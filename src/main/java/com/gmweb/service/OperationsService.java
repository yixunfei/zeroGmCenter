package com.gmweb.service;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import com.gmweb.security.TenantContext;

@Service
public class OperationsService {
  private final MailRepository mails;
  private final AnnouncementRepository announcements;
  private final RedeemCodeRepository codes;
  private final ZoneRepository zones;
  private final AuditService audit;
  private final OperationRemoteAdapters adapters;
  private final RedeemCodeBatchRepository batches;
  private final AnnouncementSchedules announcementSchedules;
  private final MailRewardAttachments mailRewards;

  @org.springframework.beans.factory.annotation.Autowired
  public OperationsService(MailRepository m, AnnouncementRepository a, RedeemCodeRepository c,
                           ZoneRepository z, AuditService audit, OperationRemoteAdapters adapters,
                           RedeemCodeBatchRepository batches, AnnouncementSchedules announcementSchedules,
                           MailRewardAttachments mailRewards) {
    mails = m; announcements = a; codes = c; zones = z; this.audit = audit; this.adapters = adapters; this.batches = batches;
    this.announcementSchedules = announcementSchedules;
    this.mailRewards = mailRewards;
  }
  /** Compatibility constructor retained for direct tests. */
  public OperationsService(MailRepository m, AnnouncementRepository a, RedeemCodeRepository c,
                           ZoneRepository z, AuditService audit, OperationRemoteAdapters adapters) {
    this(m, a, c, z, audit, adapters, null, null, null);
  }

  public List<Object> list(String kind) {
    return list(kind, true);
  }

  public List<Object> list(String kind, boolean includeScheduledAnnouncements) {
    Long tenant = TenantContext.get() == null ? 1L : TenantContext.require();
    return switch (kind) {
      case "mails" -> new ArrayList<>(mails.findByTenantId(tenant));
      case "announcements" -> new ArrayList<>(includeScheduledAnnouncements ? announcements.findByTenantId(tenant)
          : announcements.findByTenantIdAndScheduledPublishAtIsNull(tenant));
      case "redeem-codes" -> new ArrayList<>(codes.legacyCodes(tenant, null, null));
      case "regions", "zones" -> new ArrayList<>(zones.findByTenantId(tenant));
      default -> throw new IllegalArgumentException("Unsupported operation: " + kind);
    };
  }

  public OperationPreview preview(String kind, Map<String, Object> body) {
    if (body == null) body = Map.of();
    List<String> errors = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    Map<String, Object> normalized = new LinkedHashMap<>(body);
    switch (kind) {
      case "mails" -> {
        required(body, errors, "title");
        messageContent(body, normalized, errors);
        String scope = textOr(body, "targetScope", "ALL");
        if (!Set.of("ALL", "REGION", "PLAYER").contains(scope)) errors.add("targetScope must be ALL, REGION or PLAYER");
        validateMailTargets(scope, body, errors);
        String timezone = textOr(body, "timezone", "UTC");
        ZoneId zone = null;
        try {
          zone = ZoneId.of(timezone);
        } catch (java.time.DateTimeException invalid) {
          errors.add("timezone must be a valid ZoneId");
        }
        if (body.containsKey(MailLocalSchedule.LOCAL_AT)) {
          if (zone != null) MailLocalSchedule.preview(body, normalized, zone, Instant.now(), errors);
        } else if (body.containsKey("scheduledAt")) {
          try { Instant.parse(String.valueOf(body.get("scheduledAt"))); }
          catch (java.time.format.DateTimeParseException invalid) { errors.add("scheduledAt must be ISO-8601"); }
        }
        normalized.put("timezone", timezone);
        normalized.put("targetScope", scope);
        if (body.containsKey(MailRewardAttachments.FIELD)) {
          normalized.remove(MailRewardAttachments.FIELD);
          if (body.containsKey("reward")) errors.add("请为邮件选择一种奖励格式");
          if (errors.isEmpty()) {
            try {
              if (mailRewards == null) throw new IllegalArgumentException("邮件奖励目录不可用");
              normalized.put("reward", mailRewards.resolve(body.get(MailRewardAttachments.FIELD)));
            } catch (IllegalArgumentException invalid) {
              errors.add(invalid.getMessage());
            }
          }
        } else if (!body.containsKey("reward")) warnings.add("未设置奖励，邮件将只发送文本内容");
      }
      case "announcements" -> {
        required(body, errors, "title");
        messageContent(body, normalized, errors);
        normalized.put("region", textOr(body, "region", "ALL"));
        if (body.containsKey(AnnouncementWindow.FIELD) && errors.isEmpty()) {
          normalized.put("region", body.getOrDefault("region", "ALL"));
          try {
            announcementSchedules.preview(normalized, Instant.now());
          } catch (IllegalArgumentException invalid) {
            errors.add(invalid.getMessage());
          }
        }
      }
      case "redeem-codes" -> {
        required(body, errors, "batchName", "reward");
        int count = integer(body, "quantity", 1, errors);
        if (count > 10000) errors.add("quantity must be no greater than 10000");
        normalized.put("quantity", count);
      }
      case "regions", "zones" -> {
        required(body, errors, "name", "region");
        String status = textOr(body, "status", "ONLINE");
        if (!Set.of("ONLINE", "MAINTENANCE", "OFFLINE").contains(status)) errors.add("status must be ONLINE, MAINTENANCE or OFFLINE");
        normalized.put("status", status);
      }
      case "data-mutations" -> {
        required(body, errors, "mutationType", "reason");
        String mutation = textOr(body, "mutationType", "");
        if (!Set.of("GRANT_ITEM", "GRANT_CURRENCY", "SET_PLAYER_STATUS").contains(mutation)) errors.add("mutationType is not allowed");
        if (!(body.get("targetPlayerIds") instanceof Collection<?> targets) || targets.isEmpty()) errors.add("targetPlayerIds must contain at least one player");
        if (!body.containsKey("payload")) errors.add("payload is required");
        normalized.put("dryRun", true);
      }
      default -> throw new IllegalArgumentException("Unsupported operation: " + kind);
    }
    int targetCount = targetCount(kind, body);
    if (targetCount == 0 && errors.isEmpty()) warnings.add("当前条件未匹配到目标，提交后不会产生实际影响");
    return new OperationPreview(kind, true, errors.isEmpty(), targetCount, errors, warnings, normalized);
  }

  private static void messageContent(Map<String, Object> body, Map<String, Object> normalized, List<String> errors) {
    if (!body.containsKey(OperationMessageContent.BLOCKS)) {
      if (body.containsKey("content") && String.valueOf(body.get("content")).isBlank())
        errors.add("content is required");
      return;
    }
    normalized.remove(OperationMessageContent.BLOCKS);
    try {
      normalized.put("content", OperationMessageContent.render(body));
    } catch (IllegalArgumentException invalid) {
      errors.add(invalid.getMessage());
    }
  }

  private static void validateMailTargets(String scope, Map<String, Object> body, List<String> errors) {
    if ("REGION".equals(scope) && (!(body.get("region") instanceof String region) || region.isBlank()))
      errors.add("请填写目标分区");
    if (!"PLAYER".equals(scope)) return;
    if (!(body.get("playerIds") instanceof List<?> ids) || ids.isEmpty()) {
      errors.add("请至少填写一个玩家 ID");
      return;
    }
    Set<String> seen = new HashSet<>();
    for (Object id : ids) {
      String text = id instanceof String value ? value
          : (id instanceof Integer || id instanceof Long) ? id.toString() : "";
      if (text.isBlank() || text.length() > 100 || !text.equals(text.strip())
          || text.codePoints().anyMatch(Character::isISOControl)) {
        errors.add("玩家 ID 应为有效的字符串或整数");
        return;
      }
      if (!seen.add(text)) {
        errors.add("请移除重复的玩家 ID");
        return;
      }
    }
  }

  @Transactional
  public OperationResult create(String kind, Map<String, Object> body, String idem, String operator) {
    if (idem == null || idem.isBlank()) throw new IllegalArgumentException("Idempotency-Key is required");
    boolean modernRequest = body != null && body.containsKey("confirm");
    boolean structured = body != null && body.containsKey(OperationMessageContent.BLOCKS)
        && ("mails".equals(kind) || "announcements".equals(kind));
    boolean localSchedule = body != null && body.containsKey(MailLocalSchedule.LOCAL_AT) && "mails".equals(kind);
    boolean mailReward = body != null && body.containsKey(MailRewardAttachments.FIELD) && "mails".equals(kind);
    boolean scheduledNotice = body != null && body.containsKey(AnnouncementWindow.FIELD) && "announcements".equals(kind);
    if (mailReward && !Boolean.TRUE.equals(body.get("confirm"))) throw new IllegalArgumentException("请先预览并确认邮件奖励");
    OperationPreview check = modernRequest || structured || localSchedule || scheduledNotice ? preview(kind, body)
        : new OperationPreview(kind, true, true, targetCount(kind, body), List.of(), List.of(), body == null ? Map.of() : body);
    if (!check.valid()) throw new IllegalArgumentException(String.join("; ", check.errors()));
    if ((modernRequest || scheduledNotice) && !Boolean.TRUE.equals(body.get("confirm")))
      throw new IllegalArgumentException("confirm=true is required");
    String actor = operator == null ? "system" : operator;
    if (scheduledNotice) {
      Announcement notice = announcementSchedules.schedule(check.normalizedBody(), actor);
      return new OperationResult(AnnouncementSchedules.OPERATION_PREFIX + notice.getId(), notice.getStatus(), idem,
          check.targetCount(), "公告已排程");
    }
    if (structured || localSchedule || mailReward) {
      body = new LinkedHashMap<>(body);
      if (mailReward) {
        body.remove(MailRewardAttachments.FIELD);
        body.remove("confirm");
        body.put("reward", check.normalizedBody().get("reward"));
      }
      if (structured) {
        body.remove(OperationMessageContent.BLOCKS);
        body.put("content", check.normalizedBody().get("content"));
      }
      if (localSchedule) {
        body.remove(MailLocalSchedule.LOCAL_AT);
        body.remove(MailLocalSchedule.OFFSET);
        body.remove(MailLocalSchedule.OFFSET_OPTIONS);
        body.put("scheduledAt", check.normalizedBody().get("scheduledAt"));
      }
    }
    switch (kind) {
      case "mails" -> {
        Mail x = new Mail(); x.setTenantId(TenantContext.get() == null ? 1L : TenantContext.require()); x.setTitle(text(body, "title")); x.setTargetScope(textOr(body, "targetScope", "ALL"));
        x.setContent(textOr(body, "content", "")); x.setIdempotencyKey(idem);
        x.setTimezone(textOr(body, "timezone", "UTC"));
        if (body.containsKey("scheduledAt")) x.setScheduledAt(Instant.parse(String.valueOf(body.get("scheduledAt"))));
        x.setRequestPayload(writePayload(body));
        boolean future = x.getScheduledAt() != null && x.getScheduledAt().isAfter(Instant.now());
        x.setStatus(future ? "SCHEDULED" : "DISPATCHING"); x = mails.saveAndFlush(x);
        if (future) { audit.record(actor, "CREATE_mails_SCHEDULED", idem, body.toString()); return new OperationResult("mail-" + x.getId(), x.getStatus(), idem, check.targetCount(), "邮件已定时排程"); }
        var delivery = MailDelivery.attempt(adapters, body, idem);
        x.setStatus(delivery.status);
        x.setErrorSummary(delivery.note);
        mails.save(x);
        String action = switch (delivery.status) {
          case "SENT" -> "CREATE_mails";
          case "MANUAL_REVIEW" -> "CREATE_mails_REMOTE_UNKNOWN";
          default -> "CREATE_mails_REMOTE_FAILED";
        };
        audit.record(actor, action, idem, delivery.note == null ? body.toString() : delivery.note);
        return new OperationResult("mail-" + x.getId(), x.getStatus(), idem, check.targetCount(),
            delivery.note == null ? "邮件操作已受理" : delivery.note);
      }
      case "announcements" -> {
        Announcement x = new Announcement(); x.setTenantId(TenantContext.get() == null ? 1L : TenantContext.require()); x.setTitle(text(body, "title")); x.setContent(textOr(body, "content", "")); x.setRegion(textOr(body, "region", "ALL")); announcements.save(x);
        complete(x, adapters.announcement(body, idem), actor, "CREATE_announcements", idem, body);
        return new OperationResult("announcement-" + x.getId(), x.getStatus(), idem, check.targetCount(), "公告操作已受理");
      }
      case "redeem-codes" -> {
        if (batches != null && body.containsKey("quantity")) {
          RedeemCodeBatch batch = createBatch(body, idem, actor);
          complete(batch, adapters.redeem(body, idem), actor, "CREATE_redeem-codes", idem, body);
          return new OperationResult("redeem-batch-" + batch.getId(), batch.getStatus(), idem, check.targetCount(), "兑换码批次已受理");
        }
        RedeemCode x = new RedeemCode(); x.setTenantId(TenantContext.get() == null ? 1L : TenantContext.require()); x.setCode(textOr(body, "code", UUID.randomUUID().toString())); x.setBatchName(textOr(body, "batchName", "default")); x.setReward(textOr(body, "reward", "")); codes.save(x);
        complete(x, adapters.redeem(body, idem), actor, "CREATE_redeem-codes", idem, body);
        return new OperationResult("redeem-code-" + x.getId(), x.getStatus(), idem, check.targetCount(), "兑换码操作已受理");
      }
      case "regions", "zones" -> {
        Zone x = new Zone(); x.setTenantId(TenantContext.get() == null ? 1L : TenantContext.require()); x.setName(textOr(body, "name", "new-zone")); x.setRegion(textOr(body, "region", "unknown")); x.setStatus(textOr(body, "status", "ONLINE")); zones.save(x);
        complete(x, adapters.zone(body, idem), actor, "CREATE_" + kind, idem, body);
        return new OperationResult("zone-" + x.getId(), x.getStatus(), idem, check.targetCount(), "分区操作已受理");
      }
      default -> throw new IllegalArgumentException("Unsupported operation: " + kind);
    }
  }

  @Transactional
  public Announcement publishAnnouncement(Long id, String actor) {
    Long tenant = TenantContext.get() == null ? 1L : TenantContext.require();
    Announcement x = announcements.findByTenantIdAndId(tenant, id).orElseThrow(() -> new IllegalArgumentException("Announcement not found"));
    requireImmediateAnnouncement(x);
    if ("PUBLISHED".equals(x.getStatus())) throw new IllegalArgumentException("Announcement is already published");
    if (!Set.of("DRAFT", "OFFLINE").contains(x.getStatus())) throw new IllegalArgumentException("Announcement cannot be published from status " + x.getStatus());
    x.setStatus("PUBLISHED"); x.setPublishAt(Instant.now()); x.setUnpublishedAt(null); audit.record(actor, "ANNOUNCEMENT_PUBLISHED", String.valueOf(id), "lifecycle"); return announcements.save(x);
  }
  @Transactional
  public Announcement unpublishAnnouncement(Long id, String actor) {
    Long tenant = TenantContext.get() == null ? 1L : TenantContext.require();
    Announcement x = announcements.findByTenantIdAndId(tenant, id).orElseThrow(() -> new IllegalArgumentException("Announcement not found"));
    requireImmediateAnnouncement(x);
    if (!"PUBLISHED".equals(x.getStatus())) throw new IllegalArgumentException("Only published announcements can be unpublished");
    x.setStatus("OFFLINE"); x.setUnpublishedAt(Instant.now()); audit.record(actor, "ANNOUNCEMENT_UNPUBLISHED", String.valueOf(id), "lifecycle"); return announcements.save(x);
  }

  private static void requireImmediateAnnouncement(Announcement notice) {
    if (notice.getScheduledPublishAt() != null)
      throw new com.gmweb.web.OperationConflictException("定时公告由投递回执和计划窗口管理");
  }
  public List<RedeemCode> batchCodes(Long batchId) { Long tenant = TenantContext.get() == null ? 1L : TenantContext.require(); return codes.legacyCodes(tenant, batchId, null); }
  public Map<String,Object> batchStats(Long batchId) { List<RedeemCode> all=batchCodes(batchId); long redeemed=all.stream().filter(RedeemCode::isRedeemed).count(); return Map.of("batchId",batchId,"quantity",all.size(),"redeemed",redeemed,"available",all.size()-redeemed); }
  @Transactional
  public RedeemCodeBatch createBatch(Map<String,Object> body, String idem, String actor) {
    if (batches == null) throw new IllegalStateException("Batch repository unavailable");
    OperationPreview check=preview("redeem-codes",body); if(!check.valid()) throw new IllegalArgumentException(String.join("; ",check.errors()));
    if (idem==null||idem.isBlank()) throw new IllegalArgumentException("Idempotency-Key is required");
    Long tenant = TenantContext.get() == null ? 1L : TenantContext.require();
    Optional<RedeemCodeBatch> prior = batches.findByTenantIdAndIdempotencyKey(tenant, idem);
    if (prior.isPresent()) {
      if (prior.get().getGameEnvironmentId() != null)
        throw new com.gmweb.web.OperationConflictException("请求标识已用于其他发行范围");
      return prior.get();
    }
    int quantity=(Integer)check.normalizedBody().get("quantity"); RedeemCodeBatch b=new RedeemCodeBatch(); b.setTenantId(tenant); b.setName(text(body,"batchName")); b.setQuantity(quantity); b.setRewardJson(textOr(body,"reward","")); b.setIdempotencyKey(idem); b=batches.save(b);
    for(int i=0;i<quantity;i++){ RedeemCode c=new RedeemCode(); c.setTenantId(tenant); c.setCode(textOr(body,"codePrefix",b.getName())+"-"+UUID.randomUUID().toString().replace("-","")); c.setBatchName(b.getName()); c.setBatchId(b.getId()); c.setReward(textOr(body,"reward","")); codes.save(c); }
    audit.record(actor,"CREATE_redeem-code-batch",idem,"quantity="+quantity); return b;
  }


  public OperationResult mutate(Map<String, Object> body, String idem, String operator) {
    if (idem == null || idem.isBlank()) throw new IllegalArgumentException("Idempotency-Key is required");
    boolean modernRequest = body != null && (body.containsKey("confirm") || body.containsKey("mutationType"));
    if (!modernRequest) throw new IllegalArgumentException("preview and mutationType are required");
    OperationPreview check = preview("data-mutations", body);
    if (!check.valid()) throw new IllegalArgumentException(String.join("; ", check.errors()));
    if (modernRequest && !Boolean.TRUE.equals(body.get("confirm"))) throw new IllegalArgumentException("confirm=true is required");
    try {
      adapters.mutation(body, idem).block(Duration.ofSeconds(5));
      audit.record(operator, "DATA_MUTATION", String.valueOf(body.getOrDefault("target", "unknown")), body.toString());
      return new OperationResult("mutation-" + idem, "AUDITED", idem, check.targetCount(), "数据修改已审计");
    } catch (Exception e) {
      audit.record(operator, "DATA_MUTATION_REMOTE_FAILED", String.valueOf(body.getOrDefault("target", "unknown")), e.getMessage());
      return new OperationResult("mutation-" + idem, "FAILED", idem, check.targetCount(), "远程数据修改失败");
    }
  }

  private int targetCount(String kind, Map<String, Object> body) {
    if ("data-mutations".equals(kind) && body.get("targetPlayerIds") instanceof Collection<?> c) return c.size();
    if ("mails".equals(kind) && body != null && "PLAYER".equals(body.get("targetScope")))
      return body.get("playerIds") instanceof List<?> ids ? ids.size() : 0;
    if ("redeem-codes".equals(kind)) return integer(body, "quantity", 1, new ArrayList<>());
    return 1;
  }

  private void required(Map<String, Object> body, List<String> errors, String... names) { for (String name : names) if (!body.containsKey(name) || String.valueOf(body.get(name)).isBlank()) errors.add(name + " is required"); }
  private int integer(Map<String, Object> body, String key, int fallback, List<String> errors) { try { int value = body.containsKey(key) ? Integer.parseInt(String.valueOf(body.get(key))) : fallback; if (value < 1) errors.add(key + " must be at least 1"); return value; } catch (NumberFormatException e) { errors.add(key + " must be an integer"); return fallback; } }
  private String text(Map<String, Object> b, String k) { if (!b.containsKey(k) || String.valueOf(b.get(k)).isBlank()) throw new IllegalArgumentException(k + " is required"); return String.valueOf(b.get(k)); }
  private String textOr(Map<String, Object> b, String k, String d) { return b.containsKey(k) ? String.valueOf(b.get(k)) : d; }
  private String writePayload(Map<String,Object> body) { try { return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(body == null ? Map.of() : body); } catch (Exception e) { return String.valueOf(body); } }

  private <T> void complete(T entity, reactor.core.publisher.Mono<Map> call, String actor, String action, String idem, Map<String, Object> body) {
    try { call.block(Duration.ofSeconds(5)); audit.record(actor, action, idem, body.toString()); }
    catch (Exception e) {
      if (entity instanceof Announcement x) { x.setStatus("FAILED"); announcements.save(x); }
      if (entity instanceof RedeemCode x) { x.setStatus("FAILED"); codes.save(x); }
      if (entity instanceof RedeemCodeBatch x) { x.setStatus("FAILED"); batches.save(x); }
      if (entity instanceof Zone x) { x.setStatus("FAILED"); zones.save(x); }
      audit.record(actor, action + "_REMOTE_FAILED", idem, e.getMessage());
    }
  }
}
