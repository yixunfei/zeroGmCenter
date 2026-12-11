package com.gmweb.web;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.gmweb.model.User;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.JwtAuthenticationFilter;
import com.gmweb.security.JwtService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.ScopeContextService;
import com.gmweb.model.Tenant;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class LegacyExportApprovalReadFilterTest {
  @Test void jwtUserRepositoryFailureMustNotBecomeAnAnonymousRequest() {
    var jwt = new JwtService("test-only-secret-32-characters-long-1234", 900000);
    var user = new User(); user.setUsername("reader"); user.setTenantId(41L); user.setRole("OPERATOR");
    var users = mock(UserRepository.class);
    when(users.findByUsername(anyString())).thenThrow(new DataAccessResourceFailureException("sentinel"));
    var request = new MockHttpServletRequest("GET", "/api/legacy-export-approvals/pending");
    request.addHeader("Authorization", "Bearer " + jwt.issue(user));
    var filter = new JwtAuthenticationFilter(jwt, users, org.mockito.Mockito.mock(com.gmweb.service.MfaService.class),
        org.mockito.Mockito.mock(com.gmweb.service.OidcAccountLinks.class));
    assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain()))
        .isInstanceOf(DataAccessResourceFailureException.class);
  }

  @Test void scopeMustNotClassifyDownstreamProgrammingFailureAsInvalidScope() {
    var scopes = mock(ScopeContextService.class);
    when(scopes.findTenantForLegacyApprovalRead(41L)).thenReturn(java.util.Optional.of(new Tenant()));
    var request = new MockHttpServletRequest("GET", "/api/legacy-export-approvals/pending");
    TenantContext.set(41L);
    try {
      assertThatThrownBy(() -> new ScopeResolutionFilter(scopes).doFilter(request,
          new MockHttpServletResponse(), (req, res) -> { throw new IllegalArgumentException("sentinel"); }))
          .isInstanceOf(IllegalArgumentException.class);
    } finally { TenantContext.clear(); }
  }
}
