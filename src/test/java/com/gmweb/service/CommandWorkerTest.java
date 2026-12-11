package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gmweb.model.OperationTask;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.security.core.context.SecurityContextHolder;

class CommandWorkerTest {
  @AfterEach
  void clear() {
    TenantContext.clear();
    SecurityContextHolder.clearContext();
  }

  @Test
  void unifiedWorkerRestoresTheSubmittingIdentityAfterClaiming() {
    OperationTaskRepository tasks = mock(OperationTaskRepository.class);
    CommandEngineService commands = mock(CommandEngineService.class);
    OperationTask task = new OperationTask();
    task.setId(5L);
    task.setTenantId(2L);
    task.setGameId(3L);
    task.setEnvironmentId(4L);
    task.setOperatorName("alice");
    when(tasks.findDispatchable(any())).thenReturn(List.of(task));
    when(tasks.claim(eq(5L), anyString(), any(), any())).thenReturn(1);
    when(commands.execute(eq(5L), startsWith("task-worker-"))).thenAnswer(call -> {
      assertThat(TenantContext.snapshot()).isEqualTo(new TenantContext.Snapshot(2L, 3L, 4L, null, null, "alice"));
      assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo("alice");
      return task;
    });
    TenantContext.set(99L);
    assertThat(new UnifiedTaskWorker(tasks, commands, mock(MetricsService.class), 120).drain(1)).isEqualTo(1);
    assertThat(TenantContext.require()).isEqualTo(99L);
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
  }

  @Test
  void failedSettlementLeavesTheClaimForRecoveryAndRestoresTheCaller() {
    OperationTaskRepository tasks = mock(OperationTaskRepository.class);
    CommandEngineService commands = mock(CommandEngineService.class);
    OperationTask task = new OperationTask();
    task.setId(5L);
    task.setTenantId(2L);
    task.setGameId(3L);
    task.setEnvironmentId(4L);
    task.setOperatorName("alice");
    when(tasks.findDispatchable(any())).thenReturn(List.of(task));
    when(tasks.claim(eq(5L), anyString(), any(), any())).thenReturn(1);
    TenantContext.set(99L);
    TenantContext.setGame(88L);
    TenantContext.setZone(77L);
    TenantContext.setActor("caller");
    var previous = SecurityContextHolder.getContext();
    when(commands.execute(eq(5L), startsWith("command-")))
        .thenAnswer(
            i -> {
              assertThat(TenantContext.require()).isEqualTo(2L);
              assertThat(TenantContext.gameId()).isEqualTo(3L);
              assertThat(TenantContext.environmentId()).isEqualTo(4L);
              assertThat(TenantContext.zoneId()).isNull();
              assertThat(SecurityContextHolder.getContext().getAuthentication().getName())
                  .isEqualTo("alice");
              throw new IllegalStateException("lost response");
            });
    CommandTaskTransitions transitions = mock(CommandTaskTransitions.class);
    new CommandWorker(
            tasks,
            mock(ExportJobRepository.class),
            commands,
            transitions,
            mock(ExportJobService.class),
            mock(MetricsService.class),
            120)
        .processOnce();
    verifyNoInteractions(transitions);
    assertThat(TenantContext.require()).isEqualTo(99L);
    assertThat(TenantContext.gameId()).isEqualTo(88L);
    assertThat(TenantContext.zoneId()).isEqualTo(77L);
    assertThat(TenantContext.actor()).isEqualTo("caller");
    assertThat(SecurityContextHolder.getContext()).isSameAs(previous);
  }
}
