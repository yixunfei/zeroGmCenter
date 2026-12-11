package com.gmweb.repo;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.gmweb.security.*;
import com.gmweb.web.*;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.CannotCreateTransactionException;

class LegacyExportApprovalReadFilterChainTest extends LegacyApprovalReadFixture {
  @Test void matcherAndActualChainHaveOneBoundaryInCorrectOrder() {
    var matcher = LegacyApprovalReadRequestMatcher.INSTANCE;
    for (String path : List.of(PENDING, "/api/legacy-export-approvals/items/bad", SCHEDULE,
        "/api/scheduled-jobs/bad/runs/no/export-approval"))
      assertThat(matcher.matches(new MockHttpServletRequest("GET", path))).as(path).isTrue();
    for (String path : List.of(PENDING + "/", PENDING + "/extra", "/api/legacy-export-approvals/items/",
        "/api/legacy-export-approvals/items/5/extra", "/api/exports/5", "/api/exports/5/approve",
        "/api/exports/download", "/api/scheduled-jobs/8/runs", "/api/scheduled-jobs/8/runs/11", "/api/data-platform/approvals/pending"))
      assertThat(matcher.matches(new MockHttpServletRequest("GET", path))).as(path).isFalse();
    assertThat(matcher.matches(new MockHttpServletRequest("POST", PENDING))).isFalse();
    var filters = security.getFilters(PENDING);
    int outer = index(filters, LegacyApprovalReadFilterBoundary.class), jwtIndex = index(filters, JwtAuthenticationFilter.class);
    int tenant = index(filters, TenantConsistencyFilter.class), scope = index(filters, ScopeResolutionFilter.class);
    assertThat(outer).isLessThan(jwtIndex); assertThat(jwtIndex).isLessThan(tenant); assertThat(tenant).isLessThan(scope);
    assertThat(filters.stream().filter(LegacyApprovalReadFilterBoundary.class::isInstance)).hasSize(1);
    assertThat(filters.stream().filter(JwtAuthenticationFilter.class::isInstance)).hasSize(1);
    assertThat(filters.stream().filter(ScopeResolutionFilter.class::isInstance)).hasSize(1);
  }

  @Test void oldScheduleHistoryKeepsAuthenticationPermissionScopeAndGlobalError() throws Exception {
    String history = "/api/scheduled-jobs/8/runs";
    assertThat(mvc.perform(get(history)).andReturn().getResponse().getStatus()).isEqualTo(401);
    assertThat(mvc.perform(get(history).header("Authorization", token)).andReturn().getResponse().getStatus()).isEqualTo(403);
    grants.ids.add(3L);
    when(scheduledJobs.history(8L)).thenReturn(List.of());
    assertThat(mvc.perform(get(history).header("Authorization", token)).andReturn().getResponse().getStatus()).isEqualTo(200);
    verify(scheduledJobs).history(8L);
    var badScope = mvc.perform(get(history).header("Authorization", token).header("X-Game", "missing")).andReturn();
    assertThat(badScope.getResponse().getStatus()).isEqualTo(400);
    assertThat(body(badScope).path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    doThrow(new IllegalArgumentException("old-handler-marker")).when(scheduledJobs).history(8L);
    var oldError = mvc.perform(get(history).header("Authorization", token)).andReturn();
    assertThat(oldError.getResponse().getStatus()).isEqualTo(400);
    assertThat(body(oldError).path("error").path("code").asText()).isEqualTo("VALIDATION_ERROR");
    assertThat(body(oldError).path("message").asText()).isEqualTo("old-handler-marker");
  }

  @Test void jwtScopePermissionAndStoreFailuresBelongToTheExpectedBoundary() throws Exception {
    grants.ids.add(1L);
    doThrow(new DataAccessResourceFailureException("INJECTED_MARKER")).when(users).findByUsername("alice");
    error(503, "LEGACY_APPROVAL_READ_UNAVAILABLE", false); verify(users).findByUsername("alice"); verifyNoInteractions(tenants);
    doThrow(new IllegalArgumentException("INJECTED_MARKER")).when(users).findByUsername("alice");
    error(500, "INTERNAL_ERROR", false);
    doThrow(new IllegalStateException("INJECTED_MARKER")).when(users).findByUsername("alice");
    error(500, "INTERNAL_ERROR", false);
    doReturn(Optional.of(user)).when(users).findByUsername("alice");

    doThrow(new DataIntegrityViolationException("INJECTED_MARKER")).when(tenants).findById(41L);
    error(503, "LEGACY_APPROVAL_READ_UNAVAILABLE", false); verify(tenants).findById(41L);
    doThrow(new IllegalArgumentException("INJECTED_MARKER")).when(tenants).findById(41L);
    error(500, "INTERNAL_ERROR", false);
    doThrow(new IllegalStateException("INJECTED_MARKER")).when(tenants).findById(41L);
    error(500, "INTERNAL_ERROR", false);
    doReturn(Optional.of(new com.gmweb.model.Tenant())).when(tenants).findById(41L);

    doThrow(new CannotCreateTransactionException("INJECTED_MARKER")).when(rolePermissions).findByRoleId(10L);
    error(503, "LEGACY_APPROVAL_READ_UNAVAILABLE", true); verify(rolePermissions).findByRoleId(10L);
    reset(rolePermissions);
    when(rolePermissions.findByRoleId(10L)).thenAnswer(i -> {
      var grant = new com.gmweb.model.RolePermission(); grant.setPermissionId(1L); return List.of(grant);
    });
    doThrow(new DataAccessResourceFailureException("INJECTED_MARKER")).when(store).pendingPage(anyLong(), anyLong(), anyInt(), any(), any());
    error(503, "LEGACY_APPROVAL_READ_UNAVAILABLE", true);
    verify(store).pendingPage(anyLong(), anyLong(), anyInt(), any(), any());
  }

  @Test void securityFailuresAndInvalidTokensDoNotLeakOrLeaveContexts() throws Exception {
    doThrow(new AccessDeniedException("INJECTED_MARKER")).when(users).findByUsername("alice");
    error(401, "AUTH_UNAUTHORIZED", false);
    doThrow(new BadCredentialsException("INJECTED_MARKER")).when(users).findByUsername("alice");
    error(401, "AUTH_UNAUTHORIZED", false);
    doReturn(Optional.of(user)).when(users).findByUsername("alice");
    doThrow(new AccessDeniedException("INJECTED_MARKER")).when(tenants).findById(41L);
    error(403, "FORBIDDEN", false);
    doReturn(Optional.empty()).when(tenants).findById(41L);
    error(403, "FORBIDDEN", false);
    doReturn(Optional.of(new com.gmweb.model.Tenant())).when(tenants).findById(41L);
    var invalid = mvc.perform(get(PENDING).header("Authorization", "Bearer definitely-not-a-jwt")).andReturn();
    assertThat(invalid.getResponse().getStatus()).isEqualTo(401);
    doReturn(Optional.empty()).when(users).findByUsername("alice"); error(401, "AUTH_UNAUTHORIZED", false);
    doReturn(Optional.of(user)).when(users).findByUsername("alice");
    user.setPermissionVersion(1); error(401, "AUTH_UNAUTHORIZED", false); user.setPermissionVersion(0);
    var tenantMismatch = mvc.perform(get(PENDING).header("Authorization", token).header("X-Tenant", "42")).andReturn();
    assertThat(tenantMismatch.getResponse().getStatus()).isEqualTo(403);
    var tenantInvalid = mvc.perform(get(PENDING).header("Authorization", token).header("X-Tenant", "not-a-tenant")).andReturn();
    assertThat(tenantInvalid.getResponse().getStatus()).isEqualTo(403);
  }

  @Test void boundedTransparentUnwrapAndCommittedOrDisconnectedResponse() throws Exception {
    var mapper = new LegacyExportApprovalReadErrorMapper();
    var anon = new AnonymousAuthenticationToken("key", "anonymous", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
    assertThat(mapper.classify(new AccessDeniedException("marker"), anon, true).status()).isEqualTo(401);
    Throwable wrapped = new DataIntegrityViolationException("marker");
    for (int i = 0; i < 8; i++) wrapped = new InvocationTargetException(wrapped);
    assertThat(mapper.classify(wrapped, null, true).status()).isEqualTo(503);
    wrapped = new InvocationTargetException(wrapped);
    assertThat(mapper.classify(wrapped, null, true).status()).isEqualTo(500);
    var a = new ServletException(); var b = new ServletException(a); a.initCause(b);
    assertThat(mapper.classify(a, null, true).status()).isEqualTo(500);
    assertThat(mapper.classify(new IllegalArgumentException(new DataIntegrityViolationException("marker")), null, true).status()).isEqualTo(500);

    var boundary = new LegacyApprovalReadFilterBoundary(mapper);
    var req = new MockHttpServletRequest("GET", PENDING);
    var res = new MockHttpServletResponse();
    assertThatThrownBy(() -> boundary.doFilter(req, res, (request, response) -> {
      response.getWriter().write("already-written"); response.flushBuffer(); throw new IllegalStateException("marker");
    })).isInstanceOf(IllegalStateException.class);
    assertThat(res.getContentAsString()).isEqualTo("already-written");
    var ioRequest = new MockHttpServletRequest("GET", PENDING);
    var ioResponse = new MockHttpServletResponse();
    assertThatThrownBy(() -> boundary.doFilter(ioRequest, ioResponse, (request, response) -> { throw new IOException("disconnect"); }))
        .isInstanceOf(IOException.class);
    assertThat(ioResponse.getContentAsString()).isEmpty();
  }

  private void error(int status, String code, boolean mvcOwner) throws Exception {
    var result = mvc.perform(get(PENDING).header("Authorization", token)).andReturn();
    assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(status);
    var envelope = body(result);
    var error = envelope.path("error");
    assertThat(error.path("code").asText()).isEqualTo(code);
    String message = switch (status) {
      case 401 -> "Authentication required";
      case 403 -> "Permission denied";
      case 503 -> "Legacy export approval read unavailable";
      default -> "Internal server error";
    };
    assertThat(envelope.path("message").asText()).isEqualTo(message);
    assertThat(error.path("details").asText()).isEqualTo(message);
    assertThat(error.path("retryable").asBoolean()).isFalse();
    assertThat(error.has("fields")).isFalse();
    if (!mvcOwner) {
      assertThat(envelope.has("data")).isTrue();
      assertThat(envelope.path("data").isNull()).isTrue();
      assertThat(envelope.has("traceId")).isFalse();
    }
    assertThat(result.getResponse().getContentAsString()).doesNotContain("INJECTED_MARKER");
    if (mvcOwner) assertThat(result.getHandler()).isInstanceOf(org.springframework.web.method.HandlerMethod.class);
    else assertThat(result.getHandler()).isNull();
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(TenantContext.get()).isNull();
  }
  private static int index(List<jakarta.servlet.Filter> filters, Class<?> type) {
    for (int i = 0; i < filters.size(); i++) if (type.isInstance(filters.get(i))) return i;
    throw new AssertionError("Filter missing: " + type.getName());
  }
}
