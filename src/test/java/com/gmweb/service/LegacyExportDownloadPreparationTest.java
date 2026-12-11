package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gmweb.model.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportDownloadLocator.*;
import com.gmweb.service.LegacyExportDownloadPreparationService.*;
import java.lang.reflect.Modifier;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-download-prepare;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false",
    "app.platform.worker.fixed-delay-ms=3600000", "spring.task.scheduling.enabled=false"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportDownloadPreparationTest extends LegacyDownloadPreparationFixture {
  @ParameterizedTest
  @ValueSource(strings = {"CSV", "JSON"})
  void bothLocatorsUseRealOwnersAndBindImmutableResult(String format) {
    if (format.equals("JSON")) job = artifact(format);
    TenantContext.setGame(99L); TenantContext.setEnvironment(98L); TenantContext.setZone(97L);
    unchanged(() -> {
      PreparedDownload result = preparation.prepare(1L, format.equals("CSV")
          ? new ById(job.getId()) : new ByToken(job.getDownloadToken()));
      assertThat(result.tenantId()).isEqualTo(1L);
      assertThat(result.jobId()).isEqualTo(job.getId());
      assertThat(result.caller()).isEqualTo("actual-caller");
      assertThat(result.requestedBy()).isEqualTo("original-requester");
      assertThat(result.queryKey()).isEqualTo(job.getQueryKey());
      assertThat(result.format()).isEqualTo(format);
      assertThat(result.objectKey()).isEqualTo(job.getObjectKey());
      assertThat(result.watermark()).isEqualTo(job.getWatermark());
      assertThat(result.factsId()).isEqualTo(job.getArtifactFactsId());
      var row = factRows.findById(result.factsId()).orElseThrow();
      var facts = LegacyExportArtifactFactsCodec.decode(
          row.getPayloadJson().getBytes(java.nio.charset.StandardCharsets.UTF_8), row.getPayloadSha256());
      assertThat(result.payloadSha256()).isEqualTo(row.getPayloadSha256());
      assertThat(result.artifactScope()).isEqualTo(facts.scope());
      assertThat(result.tokenExpiresAt()).isEqualTo(job.getTokenExpiresAt());
      assertThat(result.contentType()).isEqualTo(facts.content().contentType());
      assertThat(result.contentLength()).isEqualTo(facts.content().length());
      assertThat(result.contentSha256()).isEqualTo(facts.content().sha256());
      assertThat(result.toString()).isEqualTo("PreparedDownload[redacted]");
    });
    assertThat(steps).containsExactly("lock", "facts", "policy", "subject");
    assertThat(completions).containsExactly(TransactionSynchronization.STATUS_COMMITTED);
    assertThat(PreparedDownload.class.getDeclaredConstructors()).allSatisfy(
        constructor -> assertThat(Modifier.isPrivate(constructor.getModifiers())).isTrue());
    assertThat(PreparedDownload.class.getDeclaredFields()).allSatisfy(
        field -> assertThat(Modifier.isFinal(field.getModifiers())).isTrue());
  }

  @Test
  void unknownAndCrossTenantLocatorsAreIndistinguishableAndTokenIsExact() {
    ExportJob other = new ExportJob();
    other.setTenantId(2L); other.setQueryKey("foreign");
    other.setDownloadToken("foreign-locator"); other = jobs.saveAndFlush(other);
    List<LegacyExportDownloadLocator> locators = List.of(new ById(Long.MAX_VALUE),
        new ById(other.getId()), new ByToken("unknown"), new ByToken(other.getDownloadToken()),
        new ByToken(job.getDownloadToken().toLowerCase()), new ByToken(job.getDownloadToken() + " "));
    for (var locator : locators) unchanged(() -> assertThatThrownBy(
        () -> preparation.prepare(1L, locator)).isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("Download not found"));
    verifyNoInteractions(reader, policy, subject);
    assertThat(completions).hasSize(locators.size()).containsOnly(TransactionSynchronization.STATUS_ROLLED_BACK);
  }

  @ParameterizedTest
  @ValueSource(strings = {"null-auth", "anonymous", "unauthenticated", "blank-name",
      "context-missing", "context-mismatch", "auth-mismatch", "nonpositive-tenant"})
  void invalidIdentityFailsBeforeAnyJobRead(String variant) {
    switch (variant) {
      case "null-auth" -> SecurityContextHolder.clearContext();
      case "anonymous" -> SecurityContextHolder.getContext().setAuthentication(
          new AnonymousAuthenticationToken("fixture", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
      case "unauthenticated" -> SecurityContextHolder.getContext().setAuthentication(
          new UsernamePasswordAuthenticationToken("actual-caller", null));
      case "blank-name" -> authenticate(" ", 1L);
      case "context-missing" -> TenantContext.clear();
      case "context-mismatch" -> TenantContext.set(2L);
      case "auth-mismatch" -> authenticate("actual-caller", 2L);
      default -> { }
    }
    unchanged(() -> assertThatThrownBy(() -> preparation.prepare(
        variant.equals("nonpositive-tenant") ? 0L : 1L, new ById(job.getId())))
        .isExactlyInstanceOf(LegacyExportDownloadPolicyException.class)
        .hasMessage("DOWNLOAD_REVALIDATION_DENIED"));
    verifyNoInteractions(store, reader, policy, subject);
  }

  @Test
  void locatorValidationDoesNotReadTheJobOrExposeValues() {
    unchanged(() -> {
      assertThatThrownBy(() -> new ById(0)).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> new ById(-1)).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> new ByToken(null)).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> new ByToken(" ")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> preparation.prepare(1L, null)).isInstanceOf(IllegalArgumentException.class);
      assertThat(new ByToken(" Mixed " ).token()).isEqualTo(" Mixed ");
      assertThat(new ByToken(" Mixed " ).toString()).isEqualTo("ByToken[redacted]");
    });
    verifyNoInteractions(store, reader, policy, subject);
  }

  @ParameterizedTest
  @ValueSource(strings = {"PENDING", "PENDING_APPROVAL", "RUNNING", "FAILED", "REJECTED", "EXPIRED"})
  void nonSucceededStateNeverReactivatesOrReadsFacts(String status) {
    job.setStatus(status); job.setApprovalState("EXPIRED"); job.setTokenExpiresAt(null);
    jobs.saveAndFlush(job);
    unchanged(() -> assertThatThrownBy(this::prepare).isExactlyInstanceOf(NotReady.class));
    verifyNoInteractions(reader, policy, subject);
    assertThat(completions).containsExactly(TransactionSynchronization.STATUS_ROLLED_BACK);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void expiryCommitsOnlyTwoColumnsEvenWhenCallerRollsBack(boolean nullDeadline) {
    job.setTokenExpiresAt(nullDeadline ? null : Instant.parse("2020-01-01T00:00:00Z"));
    jobs.saveAndFlush(job);
    effects(() -> {
      new TransactionTemplate(transactions).executeWithoutResult(outer -> {
        assertThatThrownBy(this::prepare).isExactlyInstanceOf(TokenExpired.class);
        assertThat(completions).containsExactly(TransactionSynchronization.STATUS_COMMITTED);
        outer.setRollbackOnly();
      });
      String status = new TransactionTemplate(transactions).execute(tx ->
          jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow().getStatus());
      assertThat(status).isEqualTo(ExportJob.EXPIRED);
    }, true);
    verifyNoInteractions(reader, policy, subject);
  }

  @Test
  void expiryEqualityIsInclusiveAndApprovalDeadlineDoesNotRevokeSuccess() {
    Instant now = Instant.parse("2026-10-29T12:00:00Z");
    assertThat(LegacyExportDownloadPreparationService.tokenExpired(now, now)).isTrue();
    assertThat(LegacyExportDownloadPreparationService.tokenExpired(now.plusNanos(1), now)).isFalse();
    assertThat(LegacyExportDownloadPreparationService.tokenExpired(now.minusNanos(1), now)).isTrue();
    job.setApprovalState("APPROVED");
    job.setApprovalDecidedAt(now.minusSeconds(100)); job.setApprovalValidUntil(now.minusSeconds(1));
    jobs.saveAndFlush(job);
    unchanged(this::prepare);
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing", "digest", "definition", "field", "mask", "assignment"})
  void realPersistedChangesAreReevaluatedAndRecover(String variant) {
    String expected = mutate(variant);
    unchanged(() -> assertThatThrownBy(this::prepare).hasMessage(expected).satisfies(error -> {
      if (error instanceof LegacyExportDownloadFactsException failure)
        assertThat(failure.reason().name()).isEqualTo(expected);
      else assertThat(((LegacyExportDownloadPolicyException) error).reason().name()).isEqualTo(expected);
    }));
    assertThat(completions).containsExactly(TransactionSynchronization.STATUS_ROLLED_BACK);
    if (variant.equals("assignment")) {
      assignment.setEnabled(true); assignments.saveAndFlush(assignment);
      unchanged(() -> preparation.prepare(1L, new ByToken(job.getDownloadToken())));
      assignment.setEnabled(false); assignments.saveAndFlush(assignment);
      unchanged(() -> assertThatThrownBy(() -> preparation.prepare(1L, new ByToken(job.getDownloadToken())))
          .hasMessage("DOWNLOAD_REVALIDATION_DENIED"));
    }
  }

  private String mutate(String variant) {
    switch (variant) {
      case "missing" -> {
        jdbc.update("UPDATE export_jobs SET artifact_facts_id=NULL WHERE id=?", job.getId());
        factRows.deleteById(job.getArtifactFactsId());
        return "DOWNLOAD_FACTS_REQUIRED";
      }
      case "digest" -> {
        jdbc.update("UPDATE legacy_export_artifact_facts SET payload_sha256=? WHERE id=?",
            "0".repeat(64), job.getArtifactFactsId());
        return "DOWNLOAD_FACTS_INVALID";
      }
      case "definition" -> { definition.setStatus("DRAFT"); definitions.saveAndFlush(definition); }
      case "field", "mask" -> {
        FieldPolicy field = new FieldPolicy();
        field.setTenantId(1L); field.setResourceKind("audit-logs"); field.setFieldName("action");
        if (variant.equals("field")) field.setExportPermission("field:export:restricted");
        else { field.setMasked(true); field.setMaskPattern("FULL"); }
        fields.saveAndFlush(field);
        if (variant.equals("mask")) return "DOWNLOAD_REGENERATION_REQUIRED";
      }
      case "assignment" -> { assignment.setEnabled(false); assignments.saveAndFlush(assignment); }
      default -> throw new AssertionError(variant);
    }
    return "DOWNLOAD_REVALIDATION_DENIED";
  }

  @Test
  void infrastructureExceptionEscapesTheRealProxyUnchangedAndRollsBack() {
    var failure = new DataAccessResourceFailureException("fixture failure");
    doThrow(failure).when(factRows).findByTenantIdAndExportJobId(1L, job.getId());
    unchanged(() -> assertThatThrownBy(this::prepare).isSameAs(failure));
    assertThat(steps).containsExactly("lock", "facts");
    assertThat(completions).containsExactly(TransactionSynchronization.STATUS_ROLLED_BACK);
  }

  @Test
  void aPreloadedEntityCannotMasqueradeAsTheCurrentLockedRow() {
    unchanged(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
      ExportJob stale = jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow();
      entityManager.detach(stale);
      stale.setStatus(ExportJob.RUNNING);
      // Attach a stale snapshot without flushing it: the dedicated store must refresh it.
      ExportJob managed = entityManager.merge(stale);
      entityManager.setFlushMode(jakarta.persistence.FlushModeType.COMMIT);
      assertThat(managed.getStatus()).isEqualTo(ExportJob.RUNNING);
      assertThat(store.lockCurrent(1L, new ById(job.getId())).orElseThrow().getStatus()).isEqualTo(ExportJob.SUCCEEDED);
      tx.setRollbackOnly();
    }));
  }

  @Test
  void realSecondConnectionConflictsOnlyWithTargetAndSucceedsAfterProxyReturns() throws Exception {
    ExportJob unrelated = new ExportJob();
    unrelated.setTenantId(2L); unrelated.setQueryKey("unrelated");
    long otherId = jobs.saveAndFlush(unrelated).getId();
    try (var connection = dedicatedConnection()) {
      connection.setAutoCommit(false);
      try (var statement = connection.createStatement()) { statement.execute("SET LOCK_TIMEOUT 150"); }
      doAnswer(call -> {
        mark("facts");
        assertThat(connection).isNotSameAs(pConnection);
        contender(connection, 2L, otherId);
        connection.rollback();
        assertThatThrownBy(() -> contender(connection, 1L, job.getId()))
            .isInstanceOf(SQLException.class).satisfies(error ->
                assertThat(((SQLException) error).getErrorCode()).isEqualTo(50200));
        connection.rollback();
        return call.callRealMethod();
      }).when(reader).read(anyLong(), any());
      try {
        unchanged(this::prepare);
        contender(connection, 1L, job.getId());
        assertThat(completions).containsExactly(TransactionSynchronization.STATUS_COMMITTED);
      } finally { connection.rollback(); }
    }
  }
}
