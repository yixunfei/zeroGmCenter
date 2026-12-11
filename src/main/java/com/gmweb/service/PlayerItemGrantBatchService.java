package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.OperationTask;
import com.gmweb.model.PlayerItemGrantBatch;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.PlayerItemGrantBatchRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Persists groups of independently recoverable and auditable item grant tasks. */
@Service
public class PlayerItemGrantBatchService {
  private static final int MAX_TARGETS = 10;
  private final PlayerItemGrantBatchRepository batches;
  private final OperationTaskRepository tasks;
  private final GamePlayerLookup players;
  private final PlayerItemGrantCommand grants;
  private final CommandEngineService commands;
  private final AuthorizationService authorization;
  private final ObjectMapper mapper;
  private final AuditService audit;
  private final TransactionTemplate acceptance;

  public PlayerItemGrantBatchService(PlayerItemGrantBatchRepository batches, OperationTaskRepository tasks,
      GamePlayerLookup players, PlayerItemGrantCommand grants, CommandEngineService commands,
      AuthorizationService authorization, ObjectMapper mapper, AuditService audit, PlatformTransactionManager transactions) {
    this.batches = batches;
    this.tasks = tasks;
    this.players = players;
    this.grants = grants;
    this.commands = commands;
    this.authorization = authorization;
    this.mapper = mapper;
    this.audit = audit;
    this.acceptance = new TransactionTemplate(transactions);
    this.acceptance.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public Preview preview(Draft draft) {
    return preview(draft, grantEnvironment(), 2);
  }

  public View submit(Confirmation confirmation, String key, String actor) {
    if (key == null || key.isBlank() || key.length() > 160) throw new IllegalArgumentException("请输入有效幂等键");
    try {
      return acceptance.execute(status -> submitOnce(confirmation, key, actor));
    } catch (BatchInsertFailure failedInsert) {
      // The failed insert poisoned the first transaction and its snapshot may predate the winner.
      return acceptance.execute(status -> {
        verifyConfirmation(confirmation, grantEnvironment(), 2);
        return replay(key, actor, hash(confirmation)).orElseThrow(() -> failedInsert.original);
      });
    }
  }

  private View submitOnce(Confirmation confirmation, String key, String actor) {
    GameEnvironment environment = grantEnvironment();
    int quantity = verifyConfirmation(confirmation, environment, 2);
    String hash = hash(confirmation);
    var prior = replay(key, actor, hash);
    if (prior.isPresent()) return prior.get();

    PlayerItemGrantBatch batch = new PlayerItemGrantBatch();
    batch.setTenantId(TenantContext.require());
    batch.setGameId(environment.getGameId());
    batch.setEnvironmentId(environment.getId());
    batch.setSubmitter(actor);
    batch.setIdempotencyKey(key);
    batch.setRequestHash(hash);
    try {
      batches.saveAndFlush(batch);
    } catch (DataIntegrityViolationException failure) {
      throw new BatchInsertFailure(failure);
    }
    for (Target target : confirmation.preview().targets())
      submitTarget(batch, confirmation, target, quantity, newChildKey(), null, actor);
    audit.record(actor, "ITEM_GRANT_BATCH_SUBMITTED", batch.getId().toString(),
        "environmentId=" + batch.getEnvironmentId() + ",targets=" + confirmation.draft().characterIds().size());
    return view(batch);
  }

  private Optional<View> replay(String key, String actor, String hash) {
    return batches.findByTenantIdAndIdempotencyKey(TenantContext.require(), key).map(existing -> {
      requireBatchPermission(existing, "command:read");
      if (!actor.equals(existing.getSubmitter()) || !hash.equals(existing.getRequestHash())
          || !key.equals(existing.getIdempotencyKey()))
        throw new OperationConflictException("幂等键已用于其他发奖批次");
      return view(existing);
    });
  }

  private static final class BatchInsertFailure extends RuntimeException {
    private final DataIntegrityViolationException original;

    private BatchInsertFailure(DataIntegrityViolationException original) {
      super(original);
      this.original = original;
    }
  }

  @Transactional(readOnly = true)
  public View get(long id) {
    return view(batch(id, "command:read", false));
  }

  @Transactional(readOnly = true)
  public Receipt receipt(String key, String actor) {
    if (key == null || key.isBlank() || key.length() > 160) throw new IllegalArgumentException("请输入有效幂等键");
    Long game = TenantContext.gameId();
    Long environment = TenantContext.environmentId();
    if (game == null || environment == null || TenantContext.zoneId() != null)
      throw new IllegalArgumentException("请选择发奖批次所在游戏和环境");
    if (!authorization.hasResourcePermission(SecurityContextHolder.getContext().getAuthentication(), "command:read",
        game, environment, null)) throw new AccessDeniedException("缺少发奖批次范围权限");

    return batches.findByTenantIdAndIdempotencyKey(TenantContext.require(), key)
        .filter(batch -> game.equals(batch.getGameId()) && environment.equals(batch.getEnvironmentId())
            && actor.equals(batch.getSubmitter()) && key.equals(batch.getIdempotencyKey()))
        .map(batch -> new Receipt(batch.getId().toString()))
        .orElse(null);
  }

  @Transactional
  public View decide(long id, boolean approve, String reason, String actor) {
    var batch = batch(id, "command:approve", true);
    var targets = targets(batch).stream().filter(task -> OperationTask.PENDING_APPROVAL.equals(task.getStatus())).toList();
    if (targets.stream().anyMatch(task -> actor.equals(task.getOperatorName())))
      throw new IllegalArgumentException("申请人不能批准或驳回自己的发放目标");
    for (OperationTask target : targets) commands.approve(target.getId(), approve, reason, actor);
    if (!targets.isEmpty()) audit.record(actor, approve ? "ITEM_GRANT_BATCH_APPROVED" : "ITEM_GRANT_BATCH_REJECTED",
        batch.getId().toString(), "targets=" + targets.size());
    return view(batch);
  }

  public Confirmation previewRetry(long id, long taskId, String reason) {
    var batch = batch(id, "command:submit", false);
    var environment = grantEnvironment();
    requireSelectedEnvironment(batch, environment);
    var entries = targets(batch);
    var original = failedTarget(entries, taskId);
    if (replacement(entries, taskId) != null) throw new OperationConflictException("此目标已经提交重发申请");
    var source = PlayerItemGrantCommand.Request.parse(requestPayload(original));
    requireQuantity(environment, source.quantity());
    var item = grants.options(source.itemId()).stream().filter(option -> option.id().equals(source.itemId())).findFirst()
        .orElseThrow(() -> new OperationConflictException("原物品已从游戏目录下架"));
    var draft = new Draft(List.of(source.characterId()), item.id(), item.itemRevision(), item.catalogueStamp(),
        BigDecimal.valueOf(source.quantity()), reason);
    return new Confirmation(draft, preview(draft, environment, 1));
  }

  @Transactional
  public View submitRetry(long id, long taskId, Confirmation confirmation, String actor) {
    var batch = batch(id, "command:submit", true);
    var environment = grantEnvironment();
    requireSelectedEnvironment(batch, environment);
    int quantity = verifyConfirmation(confirmation, environment, 1);
    var entries = targets(batch);
    var original = failedTarget(entries, taskId);
    var source = PlayerItemGrantCommand.Request.parse(requestPayload(original));
    var draft = confirmation.draft();
    if (!draft.characterIds().equals(List.of(source.characterId()))
        || !draft.itemId().equals(source.itemId()) || quantity != source.quantity())
      throw new IllegalArgumentException("重发只能针对原失败角色、物品和数量");
    OperationTask previousReplacement = replacement(entries, taskId);
    String key = previousReplacement == null ? newChildKey() : previousReplacement.getIdempotencyKey();
    var task = submitTarget(batch, confirmation, confirmation.preview().targets().get(0), quantity,
        key, taskId, actor);
    if (previousReplacement != null && !previousReplacement.getId().equals(task.getId()))
      throw new OperationConflictException("此目标已经提交重发申请");
    if (previousReplacement == null)
      audit.record(actor, "ITEM_GRANT_TARGET_RETRY_SUBMITTED", batch.getId().toString(), "sourceTaskId=" + taskId + ",taskId=" + task.getId());
    return view(batch);
  }

  private Preview preview(Draft draft, GameEnvironment environment, int minimum) {
    int quantity = validateDraft(draft, minimum);
    requireQuantity(environment, quantity);
    var definition = commands.definition(environment.getPlayerItemGrantCommandKey());
    if (!PlayerItemGrantCommand.KIND.equals(definition.getExecutorKind()))
      throw new IllegalArgumentException("物品发放审批命令不可用");
    List<Target> results = new ArrayList<>();
    for (String id : draft.characterIds()) {
      var role = players.read(environment, id).itemGrant();
      if (role == null || role.commandVersion() != definition.getVersion())
        throw new OperationConflictException("角色 " + id + " 的发放目标不可用");
      var target = new Target(id, role.characterRevision(), role.lookupStamp(), role.environmentVersion(), null);
      var result = commands.preview(definition.getCommandKey(), payload(draft, target, quantity), definition.getVersion());
      if (!Boolean.TRUE.equals(result.get("valid")) || !(result.get("destinationStamp") instanceof String stamp))
        throw new OperationConflictException("角色 " + id + " 的发放预览未通过");
      results.add(new Target(id, role.characterRevision(), role.lookupStamp(), role.environmentVersion(), stamp));
    }
    return new Preview(definition.getCommandKey(), definition.getVersion(), List.copyOf(results));
  }

  private OperationTask submitTarget(PlayerItemGrantBatch batch, Confirmation confirmation, Target target, int quantity,
      String key, Long previousTask, String actor) {
    var preview = confirmation.preview();
    var task = commands.submit(preview.commandKey(), payload(confirmation.draft(), target, quantity), key, true, actor,
        true, preview.version(), target.destinationStamp());
    if (task.getItemGrantBatchId() == null) {
      if (!OperationTask.PENDING_APPROVAL.equals(task.getStatus()) || !PlayerItemGrantCommand.KIND.equals(task.getExecutorKind()))
        throw new OperationConflictException("发奖任务无法纳入当前批次");
      task.setItemGrantBatchId(batch.getId());
      task.setItemGrantPreviousTaskId(previousTask);
      tasks.saveAndFlush(task);
    } else if (!batch.getId().equals(task.getItemGrantBatchId()) || !Objects.equals(previousTask, task.getItemGrantPreviousTaskId())) {
      throw new OperationConflictException("发奖任务归属已变更");
    }
    return task;
  }

  private static String newChildKey() {
    return "item-grant-" + UUID.randomUUID();
  }

  private static Map<String, Object> payload(Draft draft, Target target, int quantity) {
    var payload = new LinkedHashMap<String, Object>();
    payload.put("characterId", target.characterId());
    payload.put("characterRevision", target.characterRevision());
    payload.put("environmentVersion", target.environmentVersion());
    payload.put("lookupStamp", target.lookupStamp());
    payload.put("itemId", draft.itemId());
    payload.put("itemRevision", draft.itemRevision());
    payload.put("catalogueStamp", draft.catalogueStamp());
    payload.put("quantity", quantity);
    payload.put("reason", draft.reason());
    return payload;
  }

  private static int verifyConfirmation(Confirmation confirmation, GameEnvironment environment, int minimum) {
    if (confirmation == null || confirmation.preview() == null) throw new IllegalArgumentException("请先预览发放");
    int quantity = validateDraft(confirmation.draft(), minimum);
    requireQuantity(environment, quantity);
    var targets = confirmation.preview().targets();
    int size = confirmation.draft().characterIds().size();
    if (!environment.getPlayerItemGrantCommandKey().equals(confirmation.preview().commandKey()) || targets == null
        || targets.size() != size || (minimum == 1 && size != 1))
      throw new IllegalArgumentException("发放预览与确认范围不一致");
    for (int index = 0; index < size; index++) {
      Target target = targets.get(index);
      if (target == null || !confirmation.draft().characterIds().get(index).equals(target.characterId())
          || !GamePlayerLookup.validRevision(target.characterRevision()) || !stamp(target.lookupStamp()) || !stamp(target.destinationStamp()))
        throw new IllegalArgumentException("发放预览目标无效");
    }
    return quantity;
  }

  private static int validateDraft(Draft draft, int minimum) {
    if (draft == null || draft.characterIds() == null || draft.characterIds().size() < minimum
        || draft.characterIds().size() > MAX_TARGETS || draft.quantity() == null || draft.reason() == null
        || draft.reason().isBlank() || draft.reason().length() > 500 || !GamePlayerLookup.validRevision(draft.itemId())
        || !draft.itemId().equals(draft.itemId().strip()) || !GamePlayerLookup.validRevision(draft.itemRevision())
        || !stamp(draft.catalogueStamp())) throw new IllegalArgumentException("发奖批次参数无效，最多 10 个角色");
    var unique = new HashSet<String>();
    for (String id : draft.characterIds()) {
      GamePlayerLookup.validateCharacterId(id);
      if (!id.equals(id.strip()) || !unique.add(id)) throw new IllegalArgumentException("请输入独立且互不重复的角色 ID");
    }
    try {
      int quantity = draft.quantity().intValueExact();
      if (quantity < 1 || quantity > PlayerItemGrantCommand.MAX_QUANTITY) throw new ArithmeticException();
      return quantity;
    } catch (ArithmeticException invalid) {
      throw new IllegalArgumentException("发放数量必须为有效正整数");
    }
  }

  private static boolean stamp(String value) {
    return value != null && value.matches("[a-f0-9]{64}");
  }

  private static void requireQuantity(GameEnvironment environment, int quantity) {
    if (quantity > environment.getPlayerItemGrantMaxQuantity())
      throw new IllegalArgumentException("数量超过此环境的单次物品发放额度");
  }

  private GameEnvironment grantEnvironment() {
    GameEnvironment environment = players.environment();
    players.requireRead(environment);
    if (!players.canGrantItems(environment)) throw new AccessDeniedException("当前环境的物品发放能力或权限不可用");
    return environment;
  }

  private PlayerItemGrantBatch batch(long id, String permission, boolean lock) {
    long tenant = TenantContext.require();
    var selected = (lock ? batches.lockBatch(tenant, id) : batches.findByTenantIdAndId(tenant, id))
        .orElseThrow(() -> new IllegalArgumentException("发奖批次不可用"));
    requireBatchPermission(selected, permission);
    return selected;
  }

  private void requireBatchPermission(PlayerItemGrantBatch batch, String permission) {
    if (TenantContext.zoneId() != null || (TenantContext.gameId() != null && !TenantContext.gameId().equals(batch.getGameId()))
        || (TenantContext.environmentId() != null && !TenantContext.environmentId().equals(batch.getEnvironmentId()))
        || !authorization.hasResourcePermission(SecurityContextHolder.getContext().getAuthentication(), permission,
            batch.getGameId(), batch.getEnvironmentId(), null)) throw new AccessDeniedException("缺少发奖批次范围权限");
  }

  private static void requireSelectedEnvironment(PlayerItemGrantBatch batch, GameEnvironment environment) {
    if (!batch.getGameId().equals(environment.getGameId()) || !batch.getEnvironmentId().equals(environment.getId()))
      throw new AccessDeniedException("请选择发奖批次所在环境");
  }

  private List<OperationTask> targets(PlayerItemGrantBatch batch) {
    return tasks.findByTenantIdAndItemGrantBatchIdOrderByIdAsc(batch.getTenantId(), batch.getId());
  }

  private static OperationTask failedTarget(List<OperationTask> entries, long id) {
    var original = entries.stream().filter(task -> Long.valueOf(id).equals(task.getId())).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("发放目标不在当前批次"));
    if (!canRetry(original)) throw new OperationConflictException("只有确认失败的目标可以重发");
    return original;
  }

  private static boolean canRetry(OperationTask task) {
    return OperationTask.FAILED.equals(task.getStatus()) && task.getSucceededItems() == 0 && !"UNKNOWN".equals(task.getFailureClass());
  }

  private static OperationTask replacement(List<OperationTask> entries, long taskId) {
    return entries.stream().filter(task -> Long.valueOf(taskId).equals(task.getItemGrantPreviousTaskId()))
        .findFirst().orElse(null);
  }

  private Map<String, Object> requestPayload(OperationTask task) {
    try {
      return mapper.readValue(task.getRequestPayload(), new TypeReference<Map<String, Object>>() {});
    } catch (JsonProcessingException broken) {
      throw new IllegalStateException("发奖任务参数不可用");
    }
  }

  private String hash(Confirmation confirmation) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(confirmation)));
    } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
      throw new IllegalStateException("发奖批次请求无法识别");
    }
  }

  private View view(PlayerItemGrantBatch batch) {
    List<OperationTask> tasks = targets(batch);
    var reviewer = SecurityContextHolder.getContext().getAuthentication();
    boolean canReviewReceipts = reviewer != null && tasks.stream().anyMatch(PlayerStatusReconciliation::hasPendingItemGrantReceipt)
        && authorization.hasResourcePermission(reviewer, "command:approve", batch.getGameId(), batch.getEnvironmentId(), null);
    Set<Long> superseded = new HashSet<>();
    tasks.stream().map(OperationTask::getItemGrantPreviousTaskId).filter(Objects::nonNull).forEach(superseded::add);
    Map<String, Integer> totals = new LinkedHashMap<>();
    List<TargetResult> results = new ArrayList<>();
    for (OperationTask task : tasks) {
      var payload = requestPayload(task);
      var request = PlayerItemGrantCommand.Request.parse(payload);
      boolean current = !superseded.contains(task.getId());
      if (current) totals.merge(task.getStatus(), 1, Integer::sum);
      boolean canReconcile = current && canReviewReceipts && !reviewer.getName().equals(task.getOperatorName())
          && PlayerStatusReconciliation.hasPendingItemGrantReceipt(task);
      results.add(new TargetResult(task.getId(), task.getItemGrantPreviousTaskId(), request.characterId(), request.itemId(),
          request.quantity(), (String) payload.get("reason"), task.getOperatorName(), task.getStatus(), task.getOperationId(), task.getResultMessage(),
          current && canRetry(task), canReconcile));
    }
    return new View(batch.getId(), batch.getGameId(), batch.getEnvironmentId(), batch.getSubmitter(), batch.getCreatedAt(), totals, results);
  }

  public record Draft(List<String> characterIds, String itemId, String itemRevision, String catalogueStamp, BigDecimal quantity,
      String reason) {}
  public record Target(String characterId, String characterRevision, String lookupStamp, long environmentVersion, String destinationStamp) {}
  public record Preview(String commandKey, long version, List<Target> targets) {}
  public record Confirmation(Draft draft, Preview preview) {}
  public record TargetResult(long taskId, Long previousTaskId, String characterId, String itemId, int quantity, String reason,
      String requestedBy, String status, String operationId, String resultMessage, boolean canRetry, boolean canReconcileReceipt) {
    @JsonProperty("taskIdText")
    public String taskIdText() { return Long.toString(taskId); }

    @JsonProperty("previousTaskIdText")
    public String previousTaskIdText() { return previousTaskId == null ? null : previousTaskId.toString(); }
  }
  public record View(long id, long gameId, long environmentId, String submitter, Instant createdAt, Map<String, Integer> totals,
      List<TargetResult> targets) {
    @JsonProperty("idText")
    public String idText() { return Long.toString(id); }
  }
  public record Receipt(String batchId) {}
}
