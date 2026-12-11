package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Announcement;
import com.gmweb.model.Tenant;
import com.gmweb.model.User;
import com.gmweb.repo.AnnouncementRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:announcement-schedules;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.worker.scheduling-enabled=false", "app.demo-data.enabled=false", "app.dynamic-api.allow-private=true"
})
class AnnouncementSchedulesTest {
  private static final MockWebServer REMOTE = new MockWebServer();

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry properties) throws Exception {
    properties.add("remote.announcement-scheduled-url", () -> REMOTE.url("/scheduled").toString());
    properties.add("remote.announcement-receipt-url", () -> REMOTE.url("/receipt").toString());
    properties.add("remote.announcement-withdrawal-url", () -> REMOTE.url("/withdraw").toString());
    String path = System.getenv("GM_ANNOUNCEMENT_TEST_MYSQL");
    if (path == null || path.isBlank()) return;
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(path)));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    properties.add("spring.datasource.url", () -> descriptor.path("url").asText());
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @AfterAll static void close() throws Exception { REMOTE.close(); }

  @Autowired private AnnouncementRepository notices;
  @Autowired private TenantRepository tenants;
  @Autowired private UserRepository users;
  @Autowired private OperationTaskRepository operationTasks;
  @Autowired private OperationsService operations;
  @Autowired private OperationTaskService tasks;
  @Autowired private AnnouncementSchedules schedules;
  @Autowired private AnnouncementReceiptReview review;
  @Autowired private AnnouncementWithdrawal withdrawal;
  @Autowired private ScheduledAnnouncementWorker worker;
  @Autowired private ObjectMapper json;
  @Autowired private AuditService audit;

  private long tenant;
  private User submitter;
  private int priorCalls;

  @BeforeEach void fixture() {
    var org = new Tenant();
    org.setName("Scheduled announcements fixture");
    org.setTenantKey("scheduled-notice-" + UUID.randomUUID());
    tenant = tenants.save(org).getId();
    var user = new User();
    user.setTenantId(tenant);
    user.setUsername("notice-" + UUID.randomUUID());
    user.setPassword("fixture-account-without-login");
    submitter = users.save(user);
    TenantContext.set(tenant);
    priorCalls = REMOTE.getRequestCount();
  }

  @AfterEach void clear() { TenantContext.clear(); }

  @Test void scheduledRequestReplaysAndCompetingWorkersPublishExactlyOnce() throws Exception {
    var body = body(true);
    String key = UUID.randomUUID().toString();
    OperationResult result = submit(body, key);
    assertThat(submit(body, key)).isEqualTo(result);
    assertThat(notices.findByTenantId(tenant)).hasSize(1);
    worker.poll();
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls);
    Announcement row = due(notice());
    var expiry = row.getScheduledExpireAt();
    receipt(row.getDeliveryOperationId(), expiry, 200);
    race(() -> { worker.poll(); return null; }, () -> { worker.poll(); return null; });
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 1);
    var request = REMOTE.takeRequest(1, TimeUnit.SECONDS);
    assertThat(request).isNotNull();
    assertThat(request.getHeader("X-Idempotency-Key")).isEqualTo(row.getDeliveryOperationId());
    var sent = json.readTree(request.getBody().readUtf8());
    assertThat(sent.path("tenantId").asText()).isEqualTo(String.valueOf(tenant));
    assertThat(sent.path("content").asText()).isEqualTo("• Scheduled test");
    assertThat(sent.path("expireAt").asText()).isEqualTo(expiry.toString());
    assertThat(notice().getStatus()).isEqualTo("PUBLISHED");
    assertThat(notice().getPublishAt()).isNotNull();
    assertThat(operationTasks.findByTenantIdAndOperationId(tenant, result.operationId()).orElseThrow().getStatus())
        .isEqualTo("PUBLISHED");
    assertThat(audit.all()).filteredOn(rowAudit -> "ANNOUNCEMENT_PUBLISHED".equals(rowAudit.getAction())).hasSize(1);
    long id = row.getId();
    assertThatThrownBy(() -> operations.unpublishAnnouncement(id, "operator")).isInstanceOf(OperationConflictException.class);
    schedules.expire(id, expiry);
    assertThat(notice().getStatus()).isEqualTo("EXPIRED");
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 1);
  }

  @Test void cancellationAndClaimHaveOneWinner() throws Exception {
    submit(body(false), UUID.randomUUID().toString());
    Announcement row = due(notice());
    UUID operationId = UUID.fromString(row.getDeliveryOperationId());
    List<Boolean> wins = race(() -> {
      TenantContext.set(tenant);
      try {
        schedules.cancel(operationId, "operator");
        return true;
      } catch (OperationConflictException otherWon) {
        return false;
      } finally {
        TenantContext.clear();
      }
    }, () -> schedules.claim(row.getId(), Instant.now()) != null);
    assertThat(wins).containsExactlyInAnyOrder(true, false);
    assertThat(notice().getStatus()).isEqualTo(wins.get(0) ? "CANCELLED" : "DISPATCHING");
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls);
  }

  @Test void mismatchedReceiptAndNonSuccessHttpAreNeverRetried() throws Exception {
    submit(body(true), UUID.randomUUID().toString());
    Announcement first = due(notice());
    receipt(first.getDeliveryOperationId(), null, 200);
    worker.poll();
    assertThat(notice().getStatus()).isEqualTo("MANUAL_REVIEW");
    assertThat(notice().getPublishAt()).isNull();
    assertThat(REMOTE.takeRequest(1, TimeUnit.SECONDS)).isNotNull();

    submit(body(false), UUID.randomUUID().toString());
    Announcement second = notices.findByTenantId(tenant).stream().filter(row -> "SCHEDULED".equals(row.getStatus()))
        .findFirst().orElseThrow();
    due(second);
    receipt(second.getDeliveryOperationId(), null, 302);
    worker.poll();
    assertThat(REMOTE.takeRequest(1, TimeUnit.SECONDS)).isNotNull();
    assertThat(notices.findById(second.getId()).orElseThrow().getStatus()).isEqualTo("MANUAL_REVIEW");
    worker.poll();
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 2);
  }

  @Test void alreadyExpiredAndPausedTenantsSendNothing() {
    submit(body(true), UUID.randomUUID().toString());
    Announcement expired = due(notice());
    expired.setScheduledExpireAt(Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.SECONDS));
    notices.save(expired);
    worker.poll();
    assertThat(notice().getStatus()).isEqualTo("EXPIRED");

    submit(body(false), UUID.randomUUID().toString());
    Announcement scheduled = notices.findByTenantId(tenant).stream().filter(row -> "SCHEDULED".equals(row.getStatus()))
        .findFirst().orElseThrow();
    due(scheduled);
    var org = tenants.findById(tenant).orElseThrow();
    org.setLifecycleState(Tenant.STATE_READ_ONLY);
    tenants.saveAndFlush(org);
    worker.poll();
    assertThat(notices.findById(scheduled.getId()).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls);
  }

  @Test void interruptedClaimAndDestinationDriftRequireReviewWithoutSending() {
    submit(body(false), UUID.randomUUID().toString());
    Announcement row = notice();
    Instant stale = Instant.now().minusSeconds(90);
    row.setScheduledPublishAt(stale.minusSeconds(10).truncatedTo(ChronoUnit.SECONDS));
    notices.save(row);
    var claim = schedules.claim(row.getId(), stale);
    assertThat(claim).isNotNull();
    worker.poll();
    assertThat(notice().getStatus()).isEqualTo("MANUAL_REVIEW");
    schedules.complete(claim, Instant.now(), AnnouncementSchedules.DispatchResult.ACKNOWLEDGED);
    assertThat(notice().getStatus()).isEqualTo("MANUAL_REVIEW");

    submit(body(false), UUID.randomUUID().toString());
    var drifted = notices.findByTenantId(tenant).stream().filter(next -> "SCHEDULED".equals(next.getStatus())).findFirst().orElseThrow();
    drifted.setDispatchDestination("0".repeat(64));
    due(drifted);
    worker.poll();
    assertThat(notices.findById(drifted.getId()).orElseThrow().getStatus()).isEqualTo("MANUAL_REVIEW");
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls);
  }

  @Test void lossOfSubmitterAuthorityCancelsBeforeDispatch() {
    submit(body(false), UUID.randomUUID().toString());
    due(notice());
    submitter.setRole("VIEWER");
    users.saveAndFlush(submitter);
    worker.poll();
    assertThat(notice().getStatus()).isEqualTo("CANCELLED");
    assertThat(notice().getDeliveryNote()).contains("已失去租户运营提交权限");
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls);
  }

  @Test void remoteReceiptRecoversAnUnknownPublicationWithoutSendingAgain() throws Exception {
    OperationResult task = submit(body(false), UUID.randomUUID().toString());
    var row = due(notice());
    UUID id = UUID.fromString(row.getDeliveryOperationId());
    assertThat(row.isReceiptLookupAvailable()).isTrue();
    REMOTE.enqueue(new MockResponse().setResponseCode(503));
    worker.poll();
    assertThat(REMOTE.takeRequest(1, TimeUnit.SECONDS).getMethod()).isEqualTo("POST");
    assertThat(notice().getStatus()).isEqualTo("MANUAL_REVIEW");
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 1);

    TenantContext.set(1L);
    assertThatThrownBy(() -> review.reconcile(id, "other tenant")).isInstanceOf(IllegalArgumentException.class);
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 1);
    TenantContext.set(tenant);

    Instant publishedAt = row.getScheduledPublishAt().plusSeconds(1);
    remoteProof(row, "other-tenant", publishedAt);
    assertThat(review.reconcile(id, "operator").getStatus()).isEqualTo("MANUAL_REVIEW");
    var query = REMOTE.takeRequest(1, TimeUnit.SECONDS);
    assertThat(query.getMethod()).isEqualTo("GET");
    assertThat(query.getRequestUrl().pathSegments()).containsExactly("receipt");
    assertThat(query.getRequestUrl().queryParameter("tenantId")).isEqualTo(Long.toString(tenant));
    assertThat(query.getRequestUrl().queryParameter("operationId")).isEqualTo(id.toString());

    remoteProof(row, Long.toString(tenant), publishedAt);
    assertThat(review.reconcile(id, "operator").getStatus()).isEqualTo("PUBLISHED");
    assertThat(REMOTE.takeRequest(1, TimeUnit.SECONDS).getMethod()).isEqualTo("GET");
    assertThat(notice().getPublishAt()).isEqualTo(publishedAt);
    assertThat(operationTasks.findByTenantIdAndOperationId(tenant, task.operationId()).orElseThrow().getStatus())
        .isEqualTo("PUBLISHED");
    assertThat(review.reconcile(id, "operator").getStatus()).isEqualTo("PUBLISHED");
    assertThat(audit.all()).filteredOn(log -> "ANNOUNCEMENT_RECEIPT_VERIFIED".equals(log.getAction())).hasSize(1);
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 3);
  }

  @Test void reconciliationChecksTheFrozenLookupAndRealPublicationWindow() throws Exception {
    submit(body(true), UUID.randomUUID().toString());
    var row = due(notice());
    UUID id = UUID.fromString(row.getDeliveryOperationId());
    row.setStatus("MANUAL_REVIEW");
    String pinnedDestination = row.getReceiptDestination();
    row.setReceiptDestination(null);
    notices.save(row);
    assertThatThrownBy(() -> review.reconcile(id, "operator")).isInstanceOf(OperationConflictException.class);
    row.setReceiptDestination("0".repeat(64));
    notices.save(row);
    assertThatThrownBy(() -> review.reconcile(id, "operator")).isInstanceOf(OperationConflictException.class);
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls);

    row.setReceiptDestination(pinnedDestination);
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    row.setScheduledPublishAt(now.minusSeconds(20));
    row.setScheduledExpireAt(now.minusSeconds(10));
    notices.save(row);
    remoteProof(row, Long.toString(tenant), now);
    assertThat(review.reconcile(id, "operator").getStatus()).isEqualTo("MANUAL_REVIEW");
    assertThat(REMOTE.takeRequest(1, TimeUnit.SECONDS)).isNotNull();
    Instant actual = now.minusSeconds(15);
    remoteProof(row, Long.toString(tenant), actual);
    assertThat(review.reconcile(id, "operator").getStatus()).isEqualTo("EXPIRED");
    assertThat(REMOTE.takeRequest(1, TimeUnit.SECONDS)).isNotNull();
    assertThat(notice().getPublishAt()).isEqualTo(actual);
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 2);
  }

  @Test void withdrawnAnnouncementUsesOneRemoteAttemptAndRecoversFromAnUnknownOutcome() throws Exception {
    Announcement published = publish(true);
    UUID id = UUID.fromString(published.getDeliveryOperationId());
    assertThat(published.isWithdrawalAvailable()).isTrue();
    TenantContext.set(1L);
    assertThatThrownBy(() -> withdrawal.withdraw(id, "other tenant")).isInstanceOf(IllegalArgumentException.class);
    TenantContext.set(tenant);
    REMOTE.enqueue(new MockResponse().setResponseCode(503));
    race(() -> withdrawInTenant(id), () -> withdrawInTenant(id));
    var unknown = notice();
    assertThat(unknown.getStatus()).isEqualTo("PUBLISHED");
    assertThat(unknown.getWithdrawalStatus()).isEqualTo("MANUAL_REVIEW");
    assertThat(unknown.getUnpublishedAt()).isNull();
    var sent = REMOTE.takeRequest(1, TimeUnit.SECONDS);
    assertThat(sent.getMethod()).isEqualTo("POST");
    assertThat(sent.getPath()).isEqualTo("/withdraw");
    assertThat(sent.getHeader("X-Idempotency-Key")).isEqualTo(unknown.getWithdrawalOperationId());
    var payload = json.readTree(sent.getBody().readUtf8());
    assertThat(payload.path("operationId").asText()).isEqualTo(unknown.getWithdrawalOperationId());
    assertThat(payload.path("announcementOperationId").asText()).isEqualTo(id.toString());
    assertThat(withdrawal.withdraw(id, "operator").getWithdrawalStatus()).isEqualTo("MANUAL_REVIEW");
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 2);

    enqueueWithdrawalProof(unknown, "unrelated-announcement");
    assertThat(review.reconcile(id, "operator").getWithdrawalStatus()).isEqualTo("MANUAL_REVIEW");
    var lookup = REMOTE.takeRequest(1, TimeUnit.SECONDS);
    assertThat(lookup.getMethod()).isEqualTo("GET");
    assertThat(lookup.getRequestUrl().queryParameter("operationId")).isEqualTo(unknown.getWithdrawalOperationId());
    enqueueWithdrawalProof(unknown, id.toString());
    assertThat(review.reconcile(id, "operator").getStatus()).isEqualTo("WITHDRAWN");
    assertThat(REMOTE.takeRequest(1, TimeUnit.SECONDS).getMethod()).isEqualTo("GET");
    assertThat(notice().getUnpublishedAt()).isEqualTo(unknown.getWithdrawalStartedAt());
    assertThat(notice().getWithdrawalStatus()).isEqualTo("CONFIRMED");
    assertThat(withdrawal.withdraw(id, "operator").getStatus()).isEqualTo("WITHDRAWN");
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 4);
    assertThat(audit.all()).filteredOn(log -> "ANNOUNCEMENT_WITHDRAWAL_VERIFIED".equals(log.getAction())).hasSize(1);
  }

  @Test void withdrawnAnnouncementRequiresCurrentPinnedCapabilityAndRecoversInterruptedClaims() throws Exception {
    Announcement row = publish(false);
    UUID id = UUID.fromString(row.getDeliveryOperationId());
    String destination = row.getWithdrawalDestination();
    row.setWithdrawalDestination(null);
    notices.save(row);
    assertThatThrownBy(() -> withdrawal.withdraw(id, "operator")).isInstanceOf(OperationConflictException.class);
    row.setWithdrawalDestination("0".repeat(64));
    notices.save(row);
    assertThatThrownBy(() -> withdrawal.withdraw(id, "operator")).isInstanceOf(OperationConflictException.class);
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 1);

    row.setWithdrawalDestination(destination);
    notices.save(row);
    var started = schedules.claimWithdrawal(id, destination, "operator").notice();
    started.setWithdrawalStartedAt(Instant.now().minusSeconds(70).truncatedTo(ChronoUnit.SECONDS));
    notices.save(started);
    worker.poll();
    assertThat(notice().getWithdrawalStatus()).isEqualTo("MANUAL_REVIEW");
    assertThat(withdrawal.withdraw(id, "operator").getStatus()).isEqualTo("PUBLISHED");
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls + 1);
  }

  @Test void previewRequiresBoundedOrderedTimeAndScheduleCancellationIsTenantScoped() {
    var body = body(true);
    assertThat(operations.preview("announcements", body).normalizedBody()).containsEntry("content", "• Scheduled test");
    body.put("schedule", Map.of("publishAt", "2040-01-01T00:00:00Z"));
    assertThat(operations.preview("announcements", body).valid()).isFalse();
    body.put("schedule", Map.of("publishAt", future(90).toString(), "expireAt", future(60).toString()));
    assertThat(operations.preview("announcements", body).valid()).isFalse();
    submit(body(false), UUID.randomUUID().toString());
    UUID operationId = UUID.fromString(notice().getDeliveryOperationId());
    TenantContext.set(1L);
    assertThatThrownBy(() -> schedules.cancel(operationId, "other tenant")).isInstanceOf(IllegalArgumentException.class);
    TenantContext.set(tenant);
    assertThat(schedules.cancel(operationId, "operator").getStatus()).isEqualTo("CANCELLED");
    assertThat(schedules.cancel(operationId, "operator").getStatus()).isEqualTo("CANCELLED");
    assertThat(audit.all()).filteredOn(event -> "ANNOUNCEMENT_CANCELLED".equals(event.getAction())).hasSize(1);
    assertThat(REMOTE.getRequestCount()).isEqualTo(priorCalls);
  }

  private OperationResult submit(Map<String, Object> body, String key) {
    String actor = submitter.getUsername();
    return tasks.execute("announcements", body, key, actor, () -> operations.create("announcements", body, key, actor));
  }

  private static Map<String, Object> body(boolean expiry) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("title", "Scheduled test");
    body.put("contentBlocks", List.of(Map.of("type", "BULLET", "text", "Scheduled test")));
    body.put("confirm", true);
    body.put("schedule", expiry ? Map.of("publishAt", future(3600).toString(), "expireAt", future(7200).toString())
        : Map.of("publishAt", future(3600).toString()));
    return body;
  }

  private static Instant future(long seconds) { return Instant.now().plusSeconds(seconds).truncatedTo(ChronoUnit.SECONDS); }

  private Announcement notice() { return notices.findByTenantId(tenant).get(0); }

  private Announcement due(Announcement notice) {
    notice.setScheduledPublishAt(Instant.now().minusSeconds(2).truncatedTo(ChronoUnit.SECONDS));
    return notices.save(notice);
  }

  private void receipt(String operationId, Instant expiry, int status) throws Exception {
    Map<String, Object> body = new LinkedHashMap<>(Map.of("operationId", operationId, "published", true));
    if (expiry != null) body.put("expireAt", expiry.toString());
    REMOTE.enqueue(new MockResponse().setResponseCode(status).addHeader("Content-Type", "application/json")
        .setBody(json.writeValueAsString(body)));
  }

  private void remoteProof(Announcement notice, String tenantId, Instant publishedAt) throws Exception {
    Map<String, Object> body = new LinkedHashMap<>(Map.of("operationId", notice.getDeliveryOperationId(),
        "published", true, "tenantId", tenantId, "publishedAt", publishedAt.toString()));
    if (notice.getScheduledExpireAt() != null) body.put("expireAt", notice.getScheduledExpireAt().toString());
    REMOTE.enqueue(new MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json")
        .setBody(json.writeValueAsString(body)));
  }

  private Announcement publish(boolean expires) throws Exception {
    submit(body(expires), UUID.randomUUID().toString());
    var row = due(notice());
    receipt(row.getDeliveryOperationId(), row.getScheduledExpireAt(), 200);
    worker.poll();
    assertThat(REMOTE.takeRequest(1, TimeUnit.SECONDS).getMethod()).isEqualTo("POST");
    return notice();
  }

  private Announcement withdrawInTenant(UUID id) {
    TenantContext.set(tenant);
    try {
      return withdrawal.withdraw(id, "operator");
    } finally {
      TenantContext.clear();
    }
  }

  private void enqueueWithdrawalProof(Announcement notice, String publicationId) throws Exception {
    var body = Map.of("operationId", notice.getWithdrawalOperationId(), "announcementOperationId", publicationId,
        "tenantId", Long.toString(tenant), "withdrawn", true, "withdrawnAt", notice.getWithdrawalStartedAt().toString());
    REMOTE.enqueue(new MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json")
        .setBody(json.writeValueAsString(body)));
  }

  private static <T> List<T> race(java.util.concurrent.Callable<T> left, java.util.concurrent.Callable<T> right)
      throws Exception {
    var pool = Executors.newFixedThreadPool(2);
    var start = new CyclicBarrier(2);
    try {
      var first = pool.submit(() -> { start.await(10, TimeUnit.SECONDS); return left.call(); });
      var second = pool.submit(() -> { start.await(10, TimeUnit.SECONDS); return right.call(); });
      return java.util.Arrays.asList(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }
  }
}
