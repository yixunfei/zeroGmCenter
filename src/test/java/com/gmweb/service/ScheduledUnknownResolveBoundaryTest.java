package com.gmweb.service;
import static org.assertj.core.api.Assertions.*;
import com.gmweb.web.ScheduledUnknownResolveErrorMapper;
import com.gmweb.security.LegacyManualResolveRequestMatcher;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
class ScheduledUnknownResolveBoundaryTest {
  @Test void databaseFailureNeverBecomesUnauthorizedAndProgramsRemain500() {
    var mapper=new ScheduledUnknownResolveErrorMapper();
    assertThat(mapper.classify(new org.springframework.dao.DataIntegrityViolationException("private"),null,true).status()).isEqualTo(503);
    for(var e: new RuntimeException[]{new IllegalArgumentException("private"),new IllegalStateException("private")}) {
      var result=mapper.classify(e,null,true);assertThat(result.status()).isEqualTo(500);assertThat(result.message()).doesNotContain("private");
    }
    assertThat(mapper.classify(new jakarta.servlet.ServletException(new org.springframework.transaction.TransactionSystemException("private")),null,true).status()).isEqualTo(503);
  }
  @Test void matcherUsesMvcSegmentsAndContext() {
    var request=new MockHttpServletRequest("POST","/ctx/api/scheduled-jobs/runs/1/resolve");request.setContextPath("/ctx");
    assertThat(LegacyManualResolveRequestMatcher.INSTANCE.matches(request)).isTrue();
    request.setMethod("GET");assertThat(LegacyManualResolveRequestMatcher.INSTANCE.matches(request)).isFalse();
    request.setMethod("POST");request.setRequestURI("/ctx/api/scheduled-jobs/runs%2F1/resolve");
    assertThat(LegacyManualResolveRequestMatcher.INSTANCE.matches(request)).isFalse();
  }
}
