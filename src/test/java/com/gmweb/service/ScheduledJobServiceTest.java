package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.repo.ScheduledJobRepository;
import com.gmweb.repo.ScheduledJobRunRepository;
import com.gmweb.security.TenantContext;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ScheduledJobServiceTest {
  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  private ScheduledJobService service(ScheduledJobRepository jobs) {
    return new ScheduledJobService(
        jobs,
        mock(ScheduledJobRunRepository.class),
        mock(CommandEngineService.class),
        mock(QueryEngineService.class),
        mock(AuditService.class),
        new ObjectMapper(),
        mock(ScheduledExecutionPolicy.class),
        mock(ScheduledRunProtocol.class),
        mock(ScheduledJobRecoveryService.class),
        "test-instance");
  }

  @Test
  void validatesCronTimezoneAndCalculatesNextRun() {
    TenantContext.set(1L);
    ScheduledJobRepository jobs = mock(ScheduledJobRepository.class);
    when(jobs.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    ScheduledJobService service = service(jobs);
    ScheduledJob saved =
        service.save(
            null,
            Map.of(
                "jobKey",
                "nightly",
                "name",
                "Nightly",
                "taskType",
                "QUERY_REFRESH",
                "targetRef",
                "players",
                "cronExpression",
                "0 0 9 * * *",
                "timezone",
                "Asia/Shanghai"),
            "operator");
    assertThat(saved.getNextRunAt()).isNotNull();
    assertThat(saved.getStatus()).isEqualTo("ACTIVE");
  }

  @Test
  void rejectsInvalidCronAndTimezone() {
    TenantContext.set(1L);
    ScheduledJobRepository jobs = mock(ScheduledJobRepository.class);
    ScheduledJobService service = service(jobs);
    assertThatThrownBy(
            () ->
                service.save(
                    null,
                    Map.of(
                        "jobKey",
                        "bad",
                        "name",
                        "Bad",
                        "taskType",
                        "QUERY_REFRESH",
                        "targetRef",
                        "players",
                        "cronExpression",
                        "not-cron",
                        "timezone",
                        "UTC"),
                    "x"))
        .hasMessageContaining("cron");
    assertThatThrownBy(
            () ->
                service.save(
                    null,
                    Map.of(
                        "jobKey",
                        "bad",
                        "name",
                        "Bad",
                        "taskType",
                        "QUERY_REFRESH",
                        "targetRef",
                        "players",
                        "cronExpression",
                        "0 0 9 * * *",
                        "timezone",
                        "Mars/Colony"),
                    "x"))
        .hasMessageContaining("timezone");
  }

  @Test
  void rejectsUnsupportedTypeAndExcessiveRetries() {
    TenantContext.set(1L);
    ScheduledJobRepository jobs = mock(ScheduledJobRepository.class);
    ScheduledJobService service = service(jobs);
    assertThatThrownBy(
            () ->
                service.save(
                    null,
                    Map.of(
                        "jobKey",
                        "bad",
                        "name",
                        "Bad",
                        "taskType",
                        "UNKNOWN",
                        "targetRef",
                        "x",
                        "cronExpression",
                        "0 0 9 * * *",
                        "timezone",
                        "UTC"),
                    "x"))
        .hasMessageContaining("taskType");
  }

  @Test
  void validatesTheNewRetryValueAndImpossibleCron() {
    TenantContext.set(1L);
    ScheduledJobService service = service(mock(ScheduledJobRepository.class));
    Map<String, Object> body =
        new java.util.HashMap<>(
            Map.of(
                "jobKey",
                "test",
                "name",
                "test",
                "taskType",
                "QUERY_REFRESH",
                "targetRef",
                "players",
                "cronExpression",
                "0 0 9 * * *",
                "timezone",
                "UTC",
                "maxRetries",
                21));
    assertThatThrownBy(() -> service.save(null, body, "alice")).hasMessageContaining("maxRetries");
    body.put("maxRetries", 0);
    body.put("cronExpression", "0 0 0 31 2 *");
    assertThatThrownBy(() -> service.save(null, body, "alice"))
        .hasMessageContaining("future occurrence");
  }

  @Test
  void actuallyDispatchesThroughProtocolAndRestoresTheCompleteCallerScope() {
    ScheduledJobRepository jobs = mock(ScheduledJobRepository.class);
    ScheduledJobRunRepository runs = mock(ScheduledJobRunRepository.class);
    ScheduledRunProtocol protocol = mock(ScheduledRunProtocol.class);
    when(runs.save(any())).thenAnswer(i -> {
      ScheduledJobRun saved = i.getArgument(0);
      saved.setId(99L);
      return saved;
    });
    when(runs.findByTenantIdAndId(any(), any()))
        .thenAnswer(
            i -> {
              ScheduledJobRun r = new ScheduledJobRun();
              r.setId(99L);
              r.setStatus(ScheduledJobRun.RUNNING);
              r.setFencingToken(1L);
              r.setOwnerId("test-instance:1");
              r.setLeaseUntil(java.time.Instant.now().plusSeconds(300));
              return java.util.Optional.of(r);
            });
    ScheduledJobService service =
        new ScheduledJobService(
            jobs,
            runs,
            mock(CommandEngineService.class),
            mock(QueryEngineService.class),
            mock(AuditService.class),
            new ObjectMapper(),
            mock(ScheduledExecutionPolicy.class),
            protocol,
            mock(ScheduledJobRecoveryService.class),
            "test-instance");
    ScheduledJob job = new ScheduledJob();
    job.setId(2L);
    job.setTenantId(2L);
    job.setGameId(20L);
    job.setEnvironmentId(21L);
    job.setTaskType("QUERY_REFRESH");
    job.setTargetRef("players");
    job.setCreatedBy("owner");
    job.setCronExpression("0 * * * * *");
    TenantContext.set(1L);
    TenantContext.setGame(10L);
    TenantContext.setEnvironment(11L);
    TenantContext.setActor("caller");
    TenantContext.setZone(12L);
    TenantContext.setTrace("trace");
    var before = TenantContext.snapshot();
    doAnswer(
            i -> {
              ScheduledJob j = i.getArgument(0);
              ScheduledJobRun r = new ScheduledJobRun();
              r.setId(99L);
              r.setTenantId(j.getTenantId());
              r.setJobId(j.getId());
              r.setIdempotencyKey(i.getArgument(1));
              r.setTriggeredBy(i.getArgument(2));
              r.setStatus(ScheduledJobRun.RUNNING);
              r.setFencingToken(1L);
              r.setOwnerId(i.getArgument(3));
              r.setLeaseUntil(java.time.Instant.now().plusSeconds(300));
              return r;
            })
        .when(protocol)
        .newRun(any(), any(), any(), any());
    doAnswer(
            i -> {
              assertThat(TenantContext.require()).isEqualTo(2L);
              assertThat(TenantContext.gameId()).isEqualTo(20L);
              assertThat(TenantContext.zoneId()).isNull();
              assertThat(TenantContext.actor()).isEqualTo("owner");
              return null;
            })
        .when(protocol)
        .executeRun(any(), anyLong(), anyLong());
    var run = service.dispatch(job, "scheduler", false);
    assertThat(run.getStatus()).isEqualTo("RUNNING");
    assertThat(run.getOwnerId()).startsWith("test-instance:");
    assertThat(run.getFencingToken()).isEqualTo(1L);
    assertThat(run.getLeaseUntil()).isNotNull();
    verify(protocol).executeRun(eq(job), anyLong(), eq(1L));
    assertThat(TenantContext.snapshot()).isEqualTo(before);
  }
}
