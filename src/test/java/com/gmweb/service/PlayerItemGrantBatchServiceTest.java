package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.OperationTask;
import com.gmweb.model.PlayerItemGrantBatch;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.PlayerItemGrantBatchRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class PlayerItemGrantBatchServiceTest {
  private static final String STAMP = "a".repeat(64);
  private final PlayerItemGrantBatchRepository batches = mock(PlayerItemGrantBatchRepository.class);
  private final OperationTaskRepository tasks = mock(OperationTaskRepository.class);
  private final GamePlayerLookup players = mock(GamePlayerLookup.class);
  private final PlayerItemGrantCommand grants = mock(PlayerItemGrantCommand.class);
  private final CommandEngineService commands = mock(CommandEngineService.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final ObjectMapper mapper = new ObjectMapper();
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final PlayerItemGrantBatchService service = new PlayerItemGrantBatchService(batches, tasks, players, grants,
      commands, authorization, mapper, mock(AuditService.class), transactions);
  private final GameEnvironment environment = new GameEnvironment();
  private final PlayerItemGrantBatch batch = new PlayerItemGrantBatch();

  @BeforeEach void setup() {
    TenantContext.set(1L);
    environment.setId(8L);
    environment.setGameId(4L);
    environment.setPlayerItemGrantMaxQuantity(10);
    when(players.environment()).thenReturn(environment);
    when(players.canGrantItems(environment)).thenReturn(true);
    batch.setId(11L);
    batch.setTenantId(1L);
    batch.setGameId(4L);
    batch.setEnvironmentId(8L);
    batch.setSubmitter("operator");
    when(batches.findByTenantIdAndId(1, 11)).thenReturn(Optional.of(batch));
    when(batches.lockBatch(1, 11)).thenReturn(Optional.of(batch));
    when(authorization.hasResourcePermission(any(), anyString(), eq(4L), eq(8L), isNull())).thenReturn(true);
  }

  @AfterEach void clear() {
    TenantContext.clear();
    SecurityContextHolder.clearContext();
  }

  @Test void duplicateRolesFractionsAndOverLimitAmountsFailBeforeTargetReads() {
    assertThatThrownBy(() -> service.preview(draft(List.of("0001", "0001"), "3"))).hasMessageContaining("重复");
    assertThatThrownBy(() -> service.preview(draft(List.of("0001", "0002"), "3.5"))).hasMessageContaining("正整数");
    assertThatThrownBy(() -> service.preview(draft(List.of("0001", "0002"), "11"))).hasMessageContaining("单次物品发放额度");
    verify(players, never()).read(any(GameEnvironment.class), anyString());
    verifyNoInteractions(commands, tasks, grants);
  }

  @Test void supersededFailuresRemainInHistoryAndUnknownTargetsCannotBeRetried() throws Exception {
    var old = task(11, "00001", OperationTask.FAILED, null, "operator");
    var retry = task(12, "00001", OperationTask.PENDING_APPROVAL, 11L, "operator");
    var unknown = task(13, "00002", OperationTask.MANUAL_REVIEW, null, "operator");
    var failure = task(14, "00003", OperationTask.FAILED, null, "operator");
    when(tasks.findByTenantIdAndItemGrantBatchIdOrderByIdAsc(1L, 11L)).thenReturn(List.of(old, retry, unknown, failure));
    var view = service.get(11);
    assertThat(view.totals()).containsExactlyInAnyOrderEntriesOf(Map.of("PENDING_APPROVAL", 1, "MANUAL_REVIEW", 1, "FAILED", 1));
    assertThat(view.targets()).extracting(PlayerItemGrantBatchService.TargetResult::canRetry).containsExactly(false, false, false, true);
    assertThat(view.targets().get(1).requestedBy()).isEqualTo("operator");
    assertThatThrownBy(() -> service.previewRetry(11, 13, "reason"))
        .isInstanceOf(OperationConflictException.class).hasMessageContaining("确认失败");
    verifyNoInteractions(grants, commands);
  }

  @Test void mixedPendingSubmittersCannotApproveAnyOfTheirOwnTargetsInBulk() throws Exception {
    var peer = task(12, "00001", OperationTask.PENDING_APPROVAL, null, "peer");
    var own = task(14, "00002", OperationTask.PENDING_APPROVAL, null, "operator");
    when(tasks.findByTenantIdAndItemGrantBatchIdOrderByIdAsc(1L, 11L)).thenReturn(List.of(peer, own));
    assertThatThrownBy(() -> service.decide(11, true, "approve", "operator")).hasMessageContaining("自己的发放目标");
    verifyNoInteractions(commands);
  }

  @Test void exposesReceiptActionOnlyForCurrentBoundTargetsOfAnIndependentScopedReviewer() throws Exception {
    var reviewer = UsernamePasswordAuthenticationToken.authenticated("reviewer", null, List.of());
    SecurityContextHolder.getContext().setAuthentication(reviewer);
    var peer = awaitingReceipt(15, "00001", "operator", STAMP);
    var own = awaitingReceipt(16, "00002", "reviewer", STAMP);
    var unbound = awaitingReceipt(17, "00003", "operator", null);
    var superseded = awaitingReceipt(18, "00004", "operator", STAMP);
    var replacement = task(19, "00004", OperationTask.PENDING_APPROVAL, 18L, "operator");
    when(tasks.findByTenantIdAndItemGrantBatchIdOrderByIdAsc(1L, 11L))
        .thenReturn(List.of(peer, own, unbound, superseded, replacement));
    assertThat(service.get(11).targets()).extracting(PlayerItemGrantBatchService.TargetResult::canReconcileReceipt)
        .containsExactly(true, false, false, false, false);

    when(authorization.hasResourcePermission(reviewer, "command:approve", 4L, 8L, null)).thenReturn(false);
    assertThat(service.get(11).targets()).noneMatch(PlayerItemGrantBatchService.TargetResult::canReconcileReceipt);
  }

  @Test void failedBatchInsertWithoutACommittedReceiptKeepsTheOriginalFailure() {
    String key = "batch-key";
    environment.setPlayerItemGrantCommandKey("fixture.grant");
    var request = new PlayerItemGrantBatchService.Confirmation(draft(List.of("00001", "00002"), "2"),
        new PlayerItemGrantBatchService.Preview("fixture.grant", 0, List.of(
            new PlayerItemGrantBatchService.Target("00001", "role-1", STAMP, 0, STAMP),
            new PlayerItemGrantBatchService.Target("00002", "role-1", STAMP, 0, STAMP))));
    var failed = new DataIntegrityViolationException("fixture constraint");
    when(transactions.getTransaction(any())).thenAnswer(ignored -> new SimpleTransactionStatus());
    when(batches.saveAndFlush(any(PlayerItemGrantBatch.class))).thenThrow(failed);

    assertThatThrownBy(() -> service.submit(request, key, "operator")).isSameAs(failed);
    verify(batches, times(2)).findByTenantIdAndIdempotencyKey(1, key);
    verify(batches).saveAndFlush(any(PlayerItemGrantBatch.class));
    verifyNoInteractions(commands, tasks);
  }

  private static PlayerItemGrantBatchService.Draft draft(List<String> ids, String quantity) {
    return new PlayerItemGrantBatchService.Draft(ids, "00009", "item-1", STAMP, new BigDecimal(quantity), "fixture");
  }

  private OperationTask task(long id, String character, String status, Long previous, String operator) throws Exception {
    var task = new OperationTask();
    task.setId(id);
    task.setItemGrantPreviousTaskId(previous);
    task.setStatus(status);
    task.setOperatorName(operator);
    task.setRequestPayload(mapper.writeValueAsString(Map.of("characterId", character, "characterRevision", "role-1",
        "environmentVersion", 0, "lookupStamp", STAMP, "itemId", "00009", "itemRevision", "item-1",
        "catalogueStamp", STAMP, "quantity", 3, "reason", "fixture")));
    return task;
  }

  private OperationTask awaitingReceipt(long id, String character, String operator, String stamp) throws Exception {
    var task = task(id, character, OperationTask.MANUAL_REVIEW, null, operator);
    task.setExecutorKind(PlayerItemGrantCommand.KIND);
    task.setFailureClass("UNKNOWN");
    task.setItemGrantReceiptStamp(stamp);
    return task;
  }
}
