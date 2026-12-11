package com.gmweb.repo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.JsonNode;
import com.gmweb.service.LegacyExportApprovalReadException;
import com.gmweb.service.LegacyExportApprovalReadException.ReadReason;
import jakarta.servlet.ServletException;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.multipart.MultipartException;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

class LegacyExportApprovalReadHttpTest extends LegacyApprovalReadFixture {
  private static final String INVALID = "LEGACY_APPROVAL_READ_INVALID_REQUEST";
  private static final String NOT_FOUND = "LEGACY_APPROVAL_READ_NOT_FOUND";
  private static final String CONFLICT = "LEGACY_APPROVAL_READ_CONFLICT";

  @Test void realStoreServiceAndSecurityServeAllThreeWithoutWritesOrSensitiveFields() throws Exception {
    grants.ids.addAll(Set.of(1L, 2L, 3L));
    export(5, 41, "alice", "PENDING_APPROVAL", "PENDING");
    export(6, 41, "bob", "PENDING_APPROVAL", "PENDING");
    export(7, 41, "alice", "PENDING_APPROVAL", "PENDING");
    export(9, 42, "alice", "PENDING_APPROVAL", "PENDING");
    job(8, 41); run(11, 8, "UNKNOWN", 5); jdbc.update("INSERT INTO audit_logs VALUES(1)");
    var before = snapshot(jdbc);

    MvcResult first = mvc.perform(get(PENDING).queryParam("limit", "1").header("Authorization", token)).andReturn();
    assertThat(first.getResponse().getStatus()).isEqualTo(200);
    JsonNode page = body(first).path("data");
    assertFields(page, "items", "hasMore", "nextAfterId", "observationTime");
    assertThat(page.path("hasMore").asBoolean()).isTrue();
    assertThat(page.path("nextAfterId").asLong()).isEqualTo(5);
    assertThat(page.path("observationTime").asText()).isEqualTo("2026-02-03T04:05:06Z");
    JsonNode item = page.path("items").get(0);
    assertFields(item, "exportId", "requestedBy", "status", "approvalState", "createdAt", "approvalDecidedAt",
        "approvalValidUntil", "manualReviewRequired", "schedule");
    assertThat(item.path("approvalDecidedAt").isNull()).isTrue();
    assertThat(item.path("approvalValidUntil").isNull()).isTrue();
    assertThat(item.path("manualReviewRequired").asBoolean()).isTrue();
    assertFields(item.path("schedule"), "linkState", "reasonCode", "runId", "parentStatus");
    assertThat(item.path("schedule").path("reasonCode").isNull()).isTrue();
    assertThat(first.getResponse().getHeader("Set-Cookie")).isNull();

    JsonNode last = body(mvc.perform(get(PENDING).queryParam("afterId", "5").queryParam("limit", "2")
        .header("Authorization", token)).andReturn()).path("data");
    assertThat(last.path("items").size()).isEqualTo(2);
    assertThat(last.path("hasMore").asBoolean()).isFalse();
    assertThat(last.path("nextAfterId").isNull()).isTrue();
    JsonNode empty = body(mvc.perform(get(PENDING).queryParam("afterId", "7").header("Authorization", token)).andReturn()).path("data");
    assertThat(empty.path("items").size()).isZero();
    JsonNode filtered = body(mvc.perform(get(PENDING).queryParam("runId", "11").queryParam("requestedBy", "alice")
        .header("Authorization", token)).andReturn()).path("data");
    assertThat(filtered.path("items").size()).isEqualTo(1);
    assertThat(body(mvc.perform(get(PENDING).queryParam("runId", "11").queryParam("requestedBy", "bob")
        .header("Authorization", token)).andReturn()).path("data").path("items").size()).isZero();

    MvcResult detail = mvc.perform(get(DETAIL).header("Authorization", token)).andReturn();
    MvcResult schedule = mvc.perform(get(SCHEDULE).header("Authorization", token)).andReturn();
    assertThat(detail.getResponse().getStatus()).isEqualTo(200);
    assertThat(schedule.getResponse().getStatus()).isEqualTo(200);
    assertThat(detail.getResponse().getHeader("Set-Cookie")).isNull();
    assertThat(schedule.getResponse().getHeader("Set-Cookie")).isNull();
    JsonNode d = body(detail).path("data"), s = body(schedule).path("data");
    assertFields(d, "exportId", "requestedBy", "status", "approvalState", "createdAt", "approvalDecidedAt",
        "approvalValidUntil", "manualReviewRequired", "schedule", "observationTime");
    assertFields(s, "exportId", "status", "approvalState", "createdAt", "approvalDecidedAt",
        "approvalValidUntil", "manualReviewRequired", "schedule", "observationTime");
    assertThat(s.has("requestedBy")).isFalse();
    assertThat(d.path("approvalDecidedAt").isNull()).isTrue();
    assertThat(d.path("approvalValidUntil").isNull()).isTrue();
    assertThat(s.path("approvalDecidedAt").isNull()).isTrue();
    assertThat(s.path("approvalValidUntil").isNull()).isTrue();
    assertThat(s.path("observationTime").asText()).isEqualTo("2026-02-03T04:05:06Z");
    assertThat(detail.getResponse().getContentAsString() + schedule.getResponse().getContentAsString()
        + first.getResponse().getContentAsString()).doesNotContain("secret-", "tenantId", "downloadUrl", "queryJson");
    assertThat(snapshot(jdbc)).isEqualTo(before);
  }

  @Test void authorizationPrecedesRawParametersHeadersAndActualUnknownLengthBody() throws Exception {
    assertError(mvc.perform(get("/api/legacy-export-approvals/items/bad").queryParam("tenant", "secret-value")
        .header("X-Game", "bad").content("secret-body")).andReturn(), 401, "AUTH_UNAUTHORIZED", null);
    assertError(mvc.perform(get("/api/legacy-export-approvals/items/bad").header("Authorization", token)
        .header("X-Game", "bad").content("secret-body")).andReturn(), 403, "FORBIDDEN", null);
    grants.ids.addAll(Set.of(1L, 2L, 3L));
    assertError(mvc.perform(get("/api/legacy-export-approvals/items/bad").header("Authorization", token)).andReturn(),
        400, INVALID, "INVALID_PATH_ID");
    assertError(mvc.perform(get(PENDING + "?limit=1&limit=2").header("Authorization", token)).andReturn(),
        400, INVALID, "DUPLICATE_PARAMETER");
    assertError(mvc.perform(get(PENDING).header("Authorization", token).header("X-Game", "", "secret-header")).andReturn(),
        400, INVALID, "UNSUPPORTED_SCOPE_HEADER");
    assertError(mvc.perform(get(DETAIL).queryParam("tenant", "secret-value").header("Authorization", token)).andReturn(),
        400, INVALID, "UNKNOWN_PARAMETER");
    assertError(mvc.perform(get(PENDING).queryParam("afterId", "0").header("Authorization", token)).andReturn(),
        400, INVALID, "INVALID_AFTER_ID");
    MockHttpServletRequest chunked = new MockHttpServletRequest("GET", PENDING) {
      @Override public int getContentLength() { return -1; }
      @Override public long getContentLengthLong() { return -1; }
    };
    chunked.setServletPath(PENDING); chunked.addHeader("Authorization", token);
    chunked.addHeader("Transfer-Encoding", "chunked"); chunked.setContent("secret-body".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertError(mvc.perform(servletContext -> chunked).andReturn(), 400, INVALID, "BODY_NOT_ALLOWED");
  }

  @Test void revokedRepositoryPermissionIsRecheckedForTheNextPage() throws Exception {
    grants.ids.add(1L);
    export(5, 41, "alice", "PENDING_APPROVAL", "PENDING");
    export(6, 41, "alice", "PENDING_APPROVAL", "PENDING");
    var first = mvc.perform(get(PENDING + "?limit=1").header("Authorization", token)).andReturn();
    assertThat(first.getResponse().getStatus()).isEqualTo(200);
    assertThat(body(first).path("data").path("nextAfterId").asLong()).isEqualTo(5);
    grants.ids.remove(1L);
    assertError(mvc.perform(get(PENDING + "?afterId=5&limit=1").header("Authorization", token)).andReturn(),
        403, "FORBIDDEN", null);
    verify(rolePermissions, atLeast(2)).findByRoleId(10L);
  }

  @Test void requestBodyProbeReadsNoMoreThanOneByte() throws Exception {
    grants.ids.add(1L);
    AtomicInteger reads = new AtomicInteger();
    MockHttpServletRequest request = new MockHttpServletRequest("GET", PENDING) {
      @Override public ServletInputStream getInputStream() {
        ServletInputStream input = super.getInputStream();
        return new ServletInputStream() {
          @Override public int read() throws IOException { reads.incrementAndGet(); return input.read(); }
          @Override public boolean isFinished() { return input.isFinished(); }
          @Override public boolean isReady() { return input.isReady(); }
          @Override public void setReadListener(ReadListener listener) { input.setReadListener(listener); }
        };
      }
    };
    request.setServletPath(PENDING); request.addHeader("Authorization", token); request.setContent("secret-body".getBytes());
    assertError(mvc.perform(servletContext -> request).andReturn(), 400, INVALID, "BODY_NOT_ALLOWED");
    assertThat(reads.get()).isEqualTo(1);
  }

  @Test void servletParameterParsingCannotConsumeTheGetBody() throws Exception {
    grants.ids.add(1L);
    var parsed = new java.util.concurrent.atomic.AtomicBoolean();
    MockHttpServletRequest request = new MockHttpServletRequest("GET", PENDING) {
      @Override public java.util.Map<String, String[]> getParameterMap() {
        parsed.set(true);
        try { getInputStream().readAllBytes(); } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
        return super.getParameterMap();
      }
    };
    request.setServletPath(PENDING); request.addHeader("Authorization", token);
    request.setContentType("application/x-www-form-urlencoded");
    request.setContent("secret-body".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertError(mvc.perform(servletContext -> request).andReturn(), 400, INVALID, "BODY_NOT_ALLOWED");
    assertThat(parsed).isFalse();
  }

  @Test void visibilityAndParentAssociationRemainServiceDecisions() throws Exception {
    export(5, 41, "alice", "PENDING_APPROVAL", "PENDING");
    export(6, 41, "alice", "SUCCEEDED", "NOT_REQUIRED");
    export(7, 41, "ALICE", "SUCCEEDED", "NOT_REQUIRED");
    export(9, 42, "alice", "PENDING_APPROVAL", "PENDING");
    job(8, 41); run(11, 8, "UNKNOWN", 5);
    grants.ids.add(1L);
    assertError(mvc.perform(get("/api/legacy-export-approvals/items/6").header("Authorization", token)).andReturn(), 404, NOT_FOUND, "NOT_FOUND");
    jdbc.update("UPDATE export_jobs SET approval_state='UNKNOWN' WHERE id=7");
    assertError(mvc.perform(get("/api/legacy-export-approvals/items/7").header("Authorization", token)).andReturn(), 404, NOT_FOUND, "NOT_FOUND");
    grants.ids.clear(); grants.ids.add(2L);
    assertThat(mvc.perform(get("/api/legacy-export-approvals/items/6").header("Authorization", token)).andReturn().getResponse().getStatus()).isEqualTo(200);
    assertError(mvc.perform(get("/api/legacy-export-approvals/items/7").header("Authorization", token)).andReturn(), 404, NOT_FOUND, "NOT_FOUND");
    assertError(mvc.perform(get("/api/legacy-export-approvals/items/9").header("Authorization", token)).andReturn(), 404, NOT_FOUND, "NOT_FOUND");
    grants.ids.add(3L);
    assertError(mvc.perform(get("/api/scheduled-jobs/99/runs/11/export-approval").header("Authorization", token)).andReturn(), 404, NOT_FOUND, "NOT_FOUND");
    jdbc.update("UPDATE scheduled_job_runs SET status='SUCCEEDED' WHERE id=11");
    assertThat(body(mvc.perform(get(SCHEDULE).header("Authorization", token)).andReturn()).path("data").path("manualReviewRequired").asBoolean()).isFalse();
    run(12, 8, "UNKNOWN", 5);
    grants.ids.add(1L);
    assertError(mvc.perform(get(PENDING).header("Authorization", token)).andReturn(), 409, CONFLICT, "SCHEDULE_LINK_AMBIGUOUS");
    assertError(mvc.perform(get(SCHEDULE).header("Authorization", token)).andReturn(), 409, CONFLICT, "SCHEDULE_LINK_AMBIGUOUS");
  }

  @Test void bothControllersUseInheritedResolverAheadOfBothGlobalAdvices() throws Exception {
    for (boolean schedule : List.of(false, true)) {
      for (RuntimeException failure : List.of(new IllegalArgumentException("INJECTED_MARKER"),
          new IllegalStateException("INJECTED_MARKER"), new MultipartException("INJECTED_MARKER"),
          new IllegalArgumentException("INJECTED_MARKER", new DataIntegrityViolationException("INJECTED_MARKER")))) {
        inject(schedule, failure);
        assertError(invoke(schedule), 500, "INTERNAL_ERROR", null);
        reset(targetService());
      }
      for (RuntimeException failure : List.of(new DataIntegrityViolationException("INJECTED_MARKER"),
          new DataAccessResourceFailureException("INJECTED_MARKER"), new CannotCreateTransactionException("INJECTED_MARKER"))) {
        inject(schedule, failure);
        assertError(invoke(schedule), 503, "LEGACY_APPROVAL_READ_UNAVAILABLE", null);
        reset(targetService());
      }
      inject(schedule, new BadCredentialsException("INJECTED_MARKER"));
      assertError(invoke(schedule), 401, "AUTH_UNAUTHORIZED", null); reset(targetService());
      inject(schedule, new AccessDeniedException("INJECTED_MARKER"));
      assertError(invoke(schedule), 403, "FORBIDDEN", null); reset(targetService());
      for (ReadReason reason : List.of(ReadReason.INVALID_LIMIT, ReadReason.NOT_FOUND, ReadReason.SCHEDULE_LINK_AMBIGUOUS)) {
        inject(schedule, LegacyExportApprovalReadException.of(reason));
        int status = reason == ReadReason.INVALID_LIMIT ? 400 : reason == ReadReason.NOT_FOUND ? 404 : 409;
        assertError(invoke(schedule), status, status == 400 ? INVALID : status == 404 ? NOT_FOUND : CONFLICT, reason.name());
        reset(targetService());
      }
      inject(schedule, new ServletException(new DataIntegrityViolationException("INJECTED_MARKER")));
      assertError(invoke(schedule), 503, "LEGACY_APPROVAL_READ_UNAVAILABLE", null); reset(targetService());
    }
    var anonymous = new org.springframework.security.authentication.AnonymousAuthenticationToken("key", "anonymous",
        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ANONYMOUS")));
    doAnswer(i -> { org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(anonymous);
      throw new AccessDeniedException("INJECTED_MARKER"); }).when(targetService()).pending(any(), any());
    assertError(invoke(false), 401, "AUTH_UNAUTHORIZED", null);
  }

  @Test void encodedRoutesRetainMvcSecurityAndJsonOwners() throws Exception {
    String[] paths = {PENDING, "/api/legacy-export-approvals/%70ending", DETAIL,
        "/api/legacy-export-approvals/%69tems/5", SCHEDULE,
        "/api/%73cheduled-jobs/8/%72uns/11/export-%61pproval"};
    export(5, 41, "alice", "PENDING_APPROVAL", "PENDING");
    job(8, 41); run(11, 8, "UNKNOWN", 5);
    var before = snapshot(jdbc);
    for (String path : paths) {
      for (String contextPath : List.of("", "/gm")) {
        var denied = mvc.perform(get(java.net.URI.create(contextPath + path)).contextPath(contextPath)
            .header("Authorization", token).header("X-Game", "missing").content("secret-body")).andReturn();
        assertError(denied, 403, "FORBIDDEN", null);
        assertThat(denied.getHandler()).isInstanceOf(org.springframework.web.method.HandlerMethod.class);
        grants.ids.addAll(Set.of(1L, 2L, 3L));
        var ok = mvc.perform(get(java.net.URI.create(contextPath + path)).contextPath(contextPath)
            .header("Authorization", token)).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        var handler = (org.springframework.web.method.HandlerMethod) ok.getHandler();
        assertThat(handler.getMethod().getName()).isEqualTo(path.contains("scheduled") || path.contains("%73cheduled")
            ? "schedule" : path.contains("tems") ? "detail" : "pending");
        assertThat(body(ok).path("data").path("observationTime").asText()).isEqualTo("2026-02-03T04:05:06Z");
        assertThat(ok.getResponse().getContentAsString()).doesNotContain("secret-", "downloadUrl", "tenantId");
        var invalid = mvc.perform(get(java.net.URI.create(contextPath + path)).contextPath(contextPath)
            .header("Authorization", token).content("secret-body")).andReturn();
        assertError(invalid, 400, INVALID, "BODY_NOT_ALLOWED");
        grants.ids.clear();
        for (RuntimeException failure : List.of(new DataAccessResourceFailureException("INJECTED_MARKER"),
            new IllegalArgumentException("INJECTED_MARKER"), new IllegalStateException("INJECTED_MARKER"))) {
          doThrow(failure).when(users).findByUsername("alice");
          var failed = mvc.perform(get(java.net.URI.create(contextPath + path)).contextPath(contextPath)
              .header("Authorization", token)).andReturn();
          assertError(failed, failure instanceof DataAccessResourceFailureException ? 503 : 500,
              failure instanceof DataAccessResourceFailureException ? "LEGACY_APPROVAL_READ_UNAVAILABLE" : "INTERNAL_ERROR", null);
          assertThat(failed.getHandler()).isNull();
          doReturn(java.util.Optional.of(user)).when(users).findByUsername("alice");
        }
      }
    }
    grants.ids.addAll(Set.of(1L, 2L, 3L));
    for (String id : List.of("+5", "%2B5", "%35")) {
      var result = mvc.perform(get(java.net.URI.create("/api/legacy-export-approvals/%69tems/" + id))
          .header("Authorization", token)).andReturn();
      assertThat(((org.springframework.web.method.HandlerMethod) result.getHandler()).getMethod().getName()).isEqualTo("detail");
      if (id.equals("%35")) assertThat(result.getResponse().getStatus()).isEqualTo(200);
      else assertError(result, 400, INVALID, "INVALID_PATH_ID");
    }
    assertThat(snapshot(jdbc)).isEqualTo(before);
  }

  @Test void encodedAdjacentPathsAndOtherMethodsKeepOldScopeBoundary() throws Exception {
    for (String path : List.of("/api/legacy-export-approvals/%70ending/extra",
        "/api/legacy-export-approvals/%69tems/5/extra", "/api/scheduled-jobs/8/%72uns",
        "/api/exports/5", "/api/data-platform/approvals/pending")) {
      var result = mvc.perform(get(java.net.URI.create(path)).header("Authorization", token)
          .header("X-Game", "missing")).andReturn();
      assertThat(result.getResponse().getStatus()).isEqualTo(400);
      assertThat(body(result).path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
      assertThat(result.getHandler()).isNull();
    }
    for (String method : List.of("POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")) {
      var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
          .request(org.springframework.http.HttpMethod.valueOf(method), java.net.URI.create("/api/legacy-export-approvals/%70ending"))
          .header("Authorization", token).header("X-Game", "missing")).andReturn();
      assertThat(result.getResponse().getStatus()).isEqualTo(400);
      assertThat(body(result).path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    }
  }

  private void inject(boolean schedule, Exception failure) throws Exception {
    if (schedule) doAnswer(i -> { throw failure; }).when(targetService()).schedule(any(), anyString(), anyString(), any());
    else doAnswer(i -> { throw failure; }).when(targetService()).pending(any(), any());
  }
  private MvcResult invoke(boolean schedule) throws Exception {
    return mvc.perform(get(schedule ? SCHEDULE : PENDING).header("Authorization", token)).andReturn();
  }
  private void assertError(MvcResult result, int status, String code, String reason) throws Exception {
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(status);
    JsonNode body = body(result), error = body.path("error");
    assertThat(body.path("success").asBoolean()).isFalse();
    assertThat(error.path("code").asText()).isEqualTo(code);
    assertThat(error.path("retryable").asBoolean()).isFalse();
    assertThat(error.path("details").asText()).isEqualTo(body.path("message").asText());
    String expectedMessage = switch (status) {
      case 400 -> "Invalid legacy export approval read request";
      case 401 -> "Authentication required";
      case 403 -> "Permission denied";
      case 404 -> "Legacy export approval read not found";
      case 409 -> "Legacy export approval read conflict";
      case 503 -> "Legacy export approval read unavailable";
      default -> "Internal server error";
    };
    assertThat(body.path("message").asText()).isEqualTo(expectedMessage);
    if (reason == null) assertThat(error.has("fields")).isFalse();
    else assertThat(error.path("fields").path("reason").asText()).isEqualTo(reason);
    assertThat(result.getResponse().getContentAsString()).doesNotContain("secret-", "INJECTED_MARKER");
  }
  private static void assertFields(JsonNode node, String... names) {
    List<String> fields = new ArrayList<>(); node.fieldNames().forEachRemaining(fields::add);
    assertThat(fields).containsExactlyInAnyOrder(names);
  }
}
