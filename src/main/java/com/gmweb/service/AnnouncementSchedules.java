package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Announcement;
import com.gmweb.model.Tenant;
import com.gmweb.model.User;
import com.gmweb.repo.AnnouncementRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AnnouncementSchedules {
  public static final String OPERATION_PREFIX = "scheduled-announcement-";
  private final AnnouncementRepository notices;
  private final OperationTaskRepository tasks;
  private final TenantRepository tenants;
  private final UserRepository users;
  private final AuthorizationService authorization;
  private final OperationRemoteAdapters adapters;
  private final ObjectMapper mapper;
  private final AuditService audit;

  public AnnouncementSchedules(AnnouncementRepository notices, OperationTaskRepository tasks, TenantRepository tenants,
      UserRepository users, AuthorizationService authorization, OperationRemoteAdapters adapters,
      ObjectMapper mapper, AuditService audit) {
    this.notices = notices;
    this.tasks = tasks;
    this.tenants = tenants;
    this.users = users;
    this.authorization = authorization;
    this.adapters = adapters;
    this.mapper = mapper;
    this.audit = audit;
  }

  void preview(Map<String, Object> normalized, Instant now) {
    AnnouncementWindow window = validate(normalized, now);
    adapters.scheduledAnnouncementDestination();
    adapters.announcementReceiptDestination();
    adapters.announcementWithdrawalDestination();
    Map<String, String> times = new LinkedHashMap<>();
    times.put("publishAt", window.publishAt().toString());
    if (window.expireAt() != null) times.put("expireAt", window.expireAt().toString());
    normalized.put(AnnouncementWindow.FIELD, times);
  }

  @Transactional
  public Announcement schedule(Map<String, Object> body, String actor) {
    AnnouncementWindow window = validate(body, Instant.now());
    long tenant = TenantContext.require();
    User submitter = users.findByUsernameAndTenantId(actor, tenant).filter(user -> canDispatch(tenant, user))
        .orElseThrow(() -> new AccessDeniedException("需要租户范围的运营提交权限"));
    Announcement notice = new Announcement();
    notice.setTenantId(tenant);
    notice.setScheduledBy(submitter.getId());
    notice.setTitle((String) body.get("title"));
    notice.setContent((String) body.get("content"));
    notice.setRegion((String) body.get("region"));
    notice.setScheduledPublishAt(window.publishAt());
    notice.setScheduledExpireAt(window.expireAt());
    notice.setDispatchDestination(adapters.scheduledAnnouncementDestination());
    notice.setReceiptDestination(adapters.announcementReceiptDestination());
    notice.setWithdrawalDestination(adapters.announcementWithdrawalDestination());
    notice.setDeliveryOperationId(UUID.randomUUID().toString());
    notice.setStatus("SCHEDULED");
    notices.save(notice);
    notice.setSchedulePayload(payload(notice));
    audit.record(actor, "ANNOUNCEMENT_SCHEDULED", notice.getId().toString(), window.publishAt().toString());
    return notice;
  }

  @Transactional
  public Delivery claim(long id, Instant now) {
    Announcement notice = notices.lockDelivery(id).orElse(null);
    if (notice == null || !"SCHEDULED".equals(notice.getStatus()) || notice.getScheduledPublishAt() == null
        || notice.getScheduledPublishAt().isAfter(now)) return null;
    if (hasExpired(notice, now)) {
      change(notice, "EXPIRED", "投递前已超过计划失效时间", "scheduler");
      return null;
    }
    if (!tenants.findById(notice.getTenantId()).map(Tenant::acceptsWrites).orElse(false)) {
      change(notice, "CANCELLED", "租户当前无法执行写操作，已取消本次投递", "scheduler");
      return null;
    }
    if (notice.getScheduledBy() == null || users.findById(notice.getScheduledBy())
        .filter(user -> canDispatch(notice.getTenantId(), user)).isEmpty()) {
      change(notice, "CANCELLED", "提交人已失去租户运营提交权限，已取消本次投递", "scheduler");
      return null;
    }
    Instant startedAt = now.truncatedTo(ChronoUnit.SECONDS);
    notice.setDispatchStartedAt(startedAt);
    change(notice, "DISPATCHING", null, "scheduler");
    return new Delivery(id, startedAt, notice.getDeliveryOperationId(), notice.getDispatchDestination(), notice.getSchedulePayload(),
        notice.getScheduledExpireAt());
  }

  @Transactional
  public void complete(Delivery delivery, Instant now, DispatchResult result) {
    Announcement notice = notices.lockDelivery(delivery.id()).orElse(null);
    if (notice == null || !"DISPATCHING".equals(notice.getStatus())
        || !delivery.startedAt().equals(notice.getDispatchStartedAt())) return;
    if ("PUBLISHED".equals(result.status())) notice.setPublishAt(now.truncatedTo(ChronoUnit.SECONDS));
    change(notice, result.status(), result.note(), "scheduler");
  }

  @Transactional
  public void recover(long id, Instant cutoff) {
    notices.lockDelivery(id).filter(notice -> "DISPATCHING".equals(notice.getStatus())
        && notice.getDispatchStartedAt() != null && !notice.getDispatchStartedAt().isAfter(cutoff))
        .ifPresent(notice -> change(notice, "MANUAL_REVIEW", "投递过程已中断，需要核对远端结果", "scheduler"));
  }

  @Transactional
  public void expire(long id, Instant now) {
    notices.lockDelivery(id).filter(notice -> "PUBLISHED".equals(notice.getStatus()) && hasExpired(notice, now))
        .ifPresent(notice -> change(notice, "EXPIRED", "已达到远端回执确认的失效时间", "scheduler"));
  }

  @Transactional
  public Announcement cancel(UUID operationId, String actor) {
    Announcement notice = lockSchedule(operationId);
    if ("CANCELLED".equals(notice.getStatus())) return notice;
    if (!"SCHEDULED".equals(notice.getStatus())) throw new OperationConflictException("公告已进入投递或已结束");
    change(notice, "CANCELLED", "计划已取消", actor);
    return notice;
  }

  @Transactional
  public Announcement applyReceipt(UUID operationId, String actor, Map<?, ?> receipt) {
    Announcement notice = lockSchedule(operationId);
    if (!"MANUAL_REVIEW".equals(notice.getStatus())) return notice;
    Instant now = Instant.now();
    Instant publishedAt = confirmedPublication(notice, receipt, now);
    if (publishedAt == null) {
      audit.record(actor, "ANNOUNCEMENT_RECEIPT_UNCONFIRMED", notice.getId().toString(), operationId.toString());
      return notice;
    }
    notice.setPublishAt(publishedAt);
    audit.record(actor, "ANNOUNCEMENT_RECEIPT_VERIFIED", notice.getId().toString(), operationId.toString());
    if (hasExpired(notice, now)) {
      change(notice, "EXPIRED", "远端回执已核对，公告已到计划失效时间", actor);
    } else {
      change(notice, "PUBLISHED", "已通过远端查询核对发布回执", actor);
    }
    return notice;
  }

  @Transactional
  public WithdrawalStart claimWithdrawal(UUID publicationId, String destination, String actor) {
    Announcement notice = lockSchedule(publicationId);
    if (notice.getWithdrawalOperationId() != null) return new WithdrawalStart(notice, false);
    if (!notice.isWithdrawalAvailable()) throw new OperationConflictException("该公告尚未配置远端撤回能力");
    if (!notice.getWithdrawalDestination().equals(destination)) throw new OperationConflictException("公告撤回地址已变更");
    Instant now = Instant.now();
    if (!"PUBLISHED".equals(notice.getStatus()) || hasExpired(notice, now))
      throw new OperationConflictException("公告当前不在可撤回的发布期间");
    notice.setWithdrawalOperationId(UUID.randomUUID().toString());
    notice.setWithdrawalStartedAt(now.truncatedTo(ChronoUnit.SECONDS));
    notice.setWithdrawalStatus("DISPATCHING");
    recordForNotice(actor, "ANNOUNCEMENT_WITHDRAWAL_STARTED", notice, notice.getWithdrawalOperationId());
    return new WithdrawalStart(notice, true);
  }

  @Transactional
  public Announcement settleWithdrawal(UUID publicationId, String actor, Map<?, ?> receipt) {
    Announcement notice = lockSchedule(publicationId);
    String state = notice.getWithdrawalStatus();
    if (!("DISPATCHING".equals(state) || "MANUAL_REVIEW".equals(state))) return notice;
    Instant withdrawnAt = confirmedWithdrawal(notice, receipt, Instant.now());
    if (withdrawnAt == null) {
      if ("DISPATCHING".equals(state)) reviewWithdrawal(notice, actor);
      else recordForNotice(actor, "ANNOUNCEMENT_WITHDRAWAL_UNCONFIRMED", notice, notice.getWithdrawalOperationId());
      return notice;
    }
    notice.setWithdrawalStatus("CONFIRMED");
    notice.setUnpublishedAt(withdrawnAt);
    recordForNotice(actor, "ANNOUNCEMENT_WITHDRAWAL_VERIFIED", notice, notice.getWithdrawalOperationId());
    change(notice, "WITHDRAWN", "已核对远端撤回回执", actor);
    return notice;
  }

  @Transactional
  public void recoverWithdrawal(long id, Instant cutoff) {
    notices.lockDelivery(id).filter(notice -> "DISPATCHING".equals(notice.getWithdrawalStatus())
        && notice.getWithdrawalStartedAt() != null && !notice.getWithdrawalStartedAt().isAfter(cutoff))
        .ifPresent(notice -> reviewWithdrawal(notice, "scheduler"));
  }

  private void reviewWithdrawal(Announcement notice, String actor) {
    notice.setWithdrawalStatus("MANUAL_REVIEW");
    recordForNotice(actor, "ANNOUNCEMENT_WITHDRAWAL_UNCONFIRMED", notice, notice.getWithdrawalOperationId());
  }

  private Announcement lockSchedule(UUID operationId) {
    return notices.lockSchedule(TenantContext.require(), operationId.toString())
        .orElseThrow(() -> new IllegalArgumentException("找不到定时公告"));
  }

  private static Instant confirmedPublication(Announcement notice, Map<?, ?> receipt, Instant now) {
    Instant expiry = notice.getScheduledExpireAt();
    if (!AnnouncementReceipt.confirms(receipt, notice.getDeliveryOperationId(), expiry)
        || !notice.getTenantId().toString().equals(receipt.get("tenantId"))) return null;
    Instant published = AnnouncementReceipt.time(receipt.get("publishedAt"));
    return isEventInWindow(published, notice.getScheduledPublishAt(), expiry, now) ? published : null;
  }

  private static Instant confirmedWithdrawal(Announcement notice, Map<?, ?> receipt, Instant now) {
    if (receipt == null || !notice.getDeliveryOperationId().equals(receipt.get("announcementOperationId"))
        || !notice.getWithdrawalOperationId().equals(receipt.get("operationId"))
        || !notice.getTenantId().toString().equals(receipt.get("tenantId"))
        || !Boolean.TRUE.equals(receipt.get("withdrawn"))) return null;
    Instant withdrawn = AnnouncementReceipt.time(receipt.get("withdrawnAt"));
    return isEventInWindow(withdrawn, notice.getWithdrawalStartedAt(), notice.getScheduledExpireAt(), now) ? withdrawn : null;
  }

  private static boolean isEventInWindow(Instant event, Instant start, Instant expiry, Instant now) {
    return event != null && event.getNano() == 0 && event.getEpochSecond() <= Integer.MAX_VALUE
        && !event.isAfter(now) && !event.isBefore(start) && (expiry == null || event.isBefore(expiry));
  }

  private AnnouncementWindow validate(Map<String, Object> body, Instant now) {
    if (!"PUBLISH".equals(body.getOrDefault("action", "PUBLISH")))
      throw new IllegalArgumentException("公告排程适用于发布操作");
    boundedText(body, "title", 200);
    boundedText(body, "content", 4000);
    boundedText(body, "region", 100);
    return AnnouncementWindow.parse(body.get(AnnouncementWindow.FIELD), now);
  }

  private void boundedText(Map<String, Object> body, String field, int limit) {
    if (!(body.get(field) instanceof String value) || value.isBlank() || value.length() > limit)
      throw new IllegalArgumentException(field + " 必须为非空文本，最多 " + limit + " 个字符");
  }

  private void change(Announcement notice, String status, String note, String actor) {
    notice.setStatus(status);
    notice.setDeliveryNote(note);
    tasks.findByTenantIdAndOperationId(notice.getTenantId(), OPERATION_PREFIX + notice.getId()).ifPresent(task -> {
      task.setStatus(status);
      task.setResultMessage(note == null ? "公告正在投递" : note);
    });
    recordForNotice(actor, "ANNOUNCEMENT_" + status, notice, note == null ? "dispatch" : note);
  }

  private void recordForNotice(String actor, String action, Announcement notice, String detail) {
    var context = TenantContext.snapshot();
    try {
      if (!notice.getTenantId().equals(context.tenantId())) {
        TenantContext.clear();
        TenantContext.set(notice.getTenantId());
      }
      audit.record(actor, action, notice.getId().toString(), detail);
    } finally {
      context.restore();
    }
  }

  private static boolean hasExpired(Announcement notice, Instant now) {
    return notice.getScheduledExpireAt() != null && !notice.getScheduledExpireAt().isAfter(now);
  }

  private boolean canDispatch(long tenant, User user) {
    if (!user.isEnabled() || !user.getTenantId().equals(tenant)
        || !("ADMIN".equals(user.getRole()) || "OPERATOR".equals(user.getRole()))) return false;
    try (var context = new BackgroundExecutionContext(tenant, null, null, user.getUsername())) {
      return authorization.hasTenantPermission(SecurityContextHolder.getContext().getAuthentication(), "operations:submit");
    }
  }

  private String payload(Announcement notice) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("operationId", notice.getDeliveryOperationId());
    body.put("tenantId", notice.getTenantId().toString());
    body.put("title", notice.getTitle());
    body.put("content", notice.getContent());
    body.put("region", notice.getRegion());
    body.put("publishAt", notice.getScheduledPublishAt().toString());
    if (notice.getScheduledExpireAt() != null) body.put("expireAt", notice.getScheduledExpireAt().toString());
    try {
      return mapper.writeValueAsString(body);
    } catch (JsonProcessingException invalid) {
      throw new IllegalStateException("无法保存公告投递载荷", invalid);
    }
  }

  public record Delivery(long id, Instant startedAt, String operationId, String destination, String payload,
                         Instant expireAt) {}

  public record WithdrawalStart(Announcement notice, boolean claimed) {}

  enum DispatchResult {
    ACKNOWLEDGED("PUBLISHED", "已核对投递回执"),
    WINDOW_ENDED("EXPIRED", "投递前已超过计划失效时间"),
    RECEIPT_INVALID("MANUAL_REVIEW", "未取得可核对的发布回执"),
    DELIVERY_UNCERTAIN("MANUAL_REVIEW", "投递结果无法确认，需要人工核对"),
    DESTINATION_INVALID("MANUAL_REVIEW", "投递配置无效，需要人工核对");

    private final String status;
    private final String note;

    DispatchResult(String status, String note) { this.status = status; this.note = note; }
    String status() { return status; }
    String note() { return note; }
  }
}
