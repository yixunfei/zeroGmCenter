package com.gmweb.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gmweb.web.ScopeResolutionFilter;
import jakarta.servlet.Filter;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.ApplicationContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;

/** Uses Boot's servlet filter registrations and its real security chain together. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-approval-read-boot;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.platform.worker.fixed-delay-ms=3600000",
    "app.scheduler.fixed-delay-ms=3600000", "app.scheduler.recovery.enabled=false"
})
@AutoConfigureMockMvc(print = org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint.NONE)
class LegacyExportApprovalReadBootFilterTest {
  @Autowired MockMvc mvc;
  @Autowired FilterChainProxy security;
  @Autowired ApplicationContext context;
  @SpyBean JwtAuthenticationFilter jwt;

  @Test void containerAndSecurityChainInvokeJwtOnceAndKeepBoundaryOrder() throws Exception {
    String path = "/api/legacy-export-approvals/pending";
    mvc.perform(get(path)).andExpect(status().isUnauthorized());
    verify(jwt, times(1)).doFilterInternal(any(), any(), any());
    List<Filter> filters = security.getFilters(path);
    assertThat(filters.stream().filter(LegacyApprovalReadFilterBoundary.class::isInstance)).hasSize(1);
    assertThat(filters.stream().filter(JwtAuthenticationFilter.class::isInstance)).hasSize(1);
    assertThat(filters.stream().filter(ScopeResolutionFilter.class::isInstance)).hasSize(1);
    assertThat(index(filters, LegacyApprovalReadFilterBoundary.class)).isLessThan(index(filters, JwtAuthenticationFilter.class));
    assertThat(index(filters, JwtAuthenticationFilter.class)).isLessThan(index(filters, TenantConsistencyFilter.class));
    assertThat(index(filters, TenantConsistencyFilter.class)).isLessThan(index(filters, ScopeResolutionFilter.class));
    assertThat(context.getBeansOfType(LegacyApprovalReadFilterBoundary.class)).isEmpty();
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(TenantContext.get()).isNull();
  }
  private static int index(List<Filter> filters, Class<?> type) {
    for (int i = 0; i < filters.size(); i++) if (type.isInstance(filters.get(i))) return i;
    throw new AssertionError(type.getName());
  }
}
