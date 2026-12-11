package com.gmweb.questions;

import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.SourceReadFailure;
import com.gmweb.questions.DashboardContract.*;
import com.gmweb.questions.QuestionCardRunner.Completion;
import com.gmweb.questions.QuestionContract.Visibility;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Slice;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DashboardService {
  private final DashboardRepository boards;
  private final DashboardCardRepository cards;
  private final DatasetQuestionRepository questions;
  private final QuestionAccess access;
  private final DatasetQueryPlanner planner;
  private final QuestionCardRunner runner;
  private final RoutingContextService scopes;
  private final RoutingJson json;
  private final AuditService audit;
  private final ThreadPoolExecutor pool;
  private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1);
  private final Semaphore refreshSlots;
  private final int maxCards;
  private final int cardTimeoutSeconds;
  private final int refreshTimeoutSeconds;
  /** At most one refresh per board at a time; a second request is refused instead of piling up tasks. */
  private final Set<Long> refreshing = ConcurrentHashMap.newKeySet();

  public DashboardService(DashboardRepository boards, DashboardCardRepository cards, DatasetQuestionRepository questions,
      QuestionAccess access, DatasetQueryPlanner planner, QuestionCardRunner runner, RoutingContextService scopes,
      RoutingJson json, AuditService audit,
      @Value("${app.dashboard.refresh-concurrency:4}") int refreshConcurrency,
      @Value("${app.dashboard.max-inflight-refreshes:8}") int maxInflightRefreshes,
      @Value("${app.dashboard.max-cards:12}") int maxCards,
      @Value("${app.dashboard.card-timeout-seconds:30}") int cardTimeoutSeconds,
      @Value("${app.dashboard.refresh-timeout-seconds:120}") int refreshTimeoutSeconds) {
    if (refreshConcurrency < 1 || refreshConcurrency > 64)
      throw new IllegalArgumentException("看板刷新并发上限必须在 1..64 之间");
    if (maxInflightRefreshes < 1 || maxInflightRefreshes > 64)
      throw new IllegalArgumentException("同时受理的看板刷新数必须在 1..64 之间");
    if (cardTimeoutSeconds < 1 || cardTimeoutSeconds > 300)
      throw new IllegalArgumentException("看板单卡超时必须在 1..300 秒之间");
    if (refreshTimeoutSeconds < cardTimeoutSeconds || refreshTimeoutSeconds > 1800)
      throw new IllegalArgumentException("看板刷新总超时必须不小于单卡超时且不超过 1800 秒");
    this.boards = boards; this.cards = cards; this.questions = questions; this.access = access;
    this.planner = planner; this.runner = runner; this.scopes = scopes; this.json = json; this.audit = audit;
    this.pool = new ThreadPoolExecutor(refreshConcurrency, refreshConcurrency, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
    this.deadlines.setRemoveOnCancelPolicy(true);
    this.refreshSlots = new Semaphore(maxInflightRefreshes);
    this.maxCards = Math.max(1, maxCards);
    this.cardTimeoutSeconds = cardTimeoutSeconds;
    this.refreshTimeoutSeconds = refreshTimeoutSeconds;
  }

  /**
   * Directory listing authorizes inside the repository query (mirroring QuestionAccess):
   * pages and hasMore therefore only ever describe readable boards, with no post-page filter
   * that could drop readable boards on later pages or leak invisible ones through hasMore.
   */
  public Catalog list(long game, String search, int page) {
    scopes.game(game); access.user();
    if (page < 0 || page > 10000 || search.length() > 160) throw new IllegalArgumentException("看板目录参数超出限制");
    QuestionAccess.DirectoryViewer viewer = access.directoryViewer();
    Slice<Dashboard> slice = boards.findVisibleByGame(TenantContext.require(), game, search.trim(),
        viewer.userId(), viewer.administrator(), org.springframework.data.domain.PageRequest.of(page, 30));
    List<View> items = slice.stream().map(board -> view(board, false)).toList();
    return new Catalog(items, page, slice.hasNext());
  }

  // The card rows and the returned board version must describe the same committed save.
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public View get(long id) { return view(readable(id), true); }

  @Transactional
  public View save(Long id, Form form, String actor) {
    access.requireManage();
    scopes.game(form.gameId());
    if (form.cards() != null && form.cards().size() > maxCards)
      throw new IllegalArgumentException("看板卡片数量超过上限 " + maxCards);
    Dashboard board = id == null ? new Dashboard() : locked(id);
    if (id != null) {
      access.requireBoardEditable(board);
      requireVersion(board, form.version());
      if (board.getGameId() != form.gameId()) throw new IllegalArgumentException("看板不能移动到其他游戏，请在目标游戏另建看板");
    }
    access.validateSharing(form.visibility(), form.teamId(), form.gameId());
    board.setTenantId(TenantContext.require()); board.setGameId(form.gameId());
    if (id == null) board.setOwnerId(access.user().getId());
    board.setName(form.name().trim()); board.setDescription(form.description());
    board.setVisibility(form.visibility().name()); board.setTeamId(form.teamId());
    board.setUpdatedAt(Instant.now());
    Dashboard saved = boards.saveAndFlush(board);
    if (form.cards() != null) replaceCards(saved, form.cards());
    audit.record(actor, id == null ? "DATASET_DASHBOARD_CREATED" : "DATASET_DASHBOARD_SAVED",
        String.valueOf(saved.getId()), "cards=" + (form.cards() == null ? 0 : form.cards().size()) + ",version=" + saved.getVersion());
    return view(saved, true);
  }

  @Transactional
  public void delete(long id, long version, String actor) {
    Dashboard board = locked(id);
    access.requireBoardEditable(board);
    requireVersion(board, version);
    boards.delete(board);
    audit.record(actor, "DATASET_DASHBOARD_DELETED", String.valueOf(id), "version=" + version);
  }

  /**
   * Re-runs every card independently under hard time bounds. A card that is unreadable, drifted,
   * deleted, failing or slow never clears the results of its neighbours; each status is reported
   * per card. Collection uses the configured total timeout, every worker task
   * is cancelled (interrupted) when abandoned, and only one refresh per board runs at a time.
   */
  public RefreshResult refresh(long id, String actor) {
    Dashboard board = readable(id);
    if (!refreshing.add(board.getId()))
      throw new IllegalStateException("该看板已有一次刷新在进行中，请等待完成后重试");
    try {
      List<DashboardCard> rows = cards.findByTenantIdAndDashboardIdOrderByPositionAscIdAsc(TenantContext.require(), board.getId());
      if (rows.isEmpty()) {
        requireCurrentBoardVersion(board);
        return new RefreshResult(board.getGameId(), board.getVersion(), List.of());
      }
      return refreshCards(board, rows, actor);
    } finally {
      refreshing.remove(board.getId());
    }
  }

  private RefreshResult refreshCards(Dashboard board, List<DashboardCard> rows, String actor) {
    if (!refreshSlots.tryAcquire()) throw new Busy();
    try {
      List<Completion> completed = executeCards(rows, actor);
      List<CardResult> results = new ArrayList<>(completed.size());
      for (int i = 0; i < completed.size(); i++) results.add(runner.reviewDelivery(rows.get(i), completed.get(i)));
      requireCurrentBoardVersion(board);
      audit.record(actor, "DATASET_DASHBOARD_REFRESHED", String.valueOf(board.getId()),
          "cards=" + results.size() + ",timeouts=" + results.stream().filter(r -> r.status() == CardStatus.TIMEOUT).count());
      return new RefreshResult(board.getGameId(), board.getVersion(), results);
    } finally {
      refreshSlots.release();
    }
  }

  static final class Busy extends RuntimeException {
    Busy() { super("看板刷新当前繁忙，请稍后重试"); }
  }

  static final class Changed extends RuntimeException {
    Changed() { super("看板已更新，请确认当前卡片后重新刷新。"); }
  }

  public ReadResult drilldown(long id, long cardId, CardDetails details, String actor) {
    Dashboard board = readable(id);
    if (board.getVersion() != details.version()) throw new Changed();
    DashboardCard card = cards.findByTenantIdAndIdAndDashboardId(TenantContext.require(), cardId, id)
        .orElseThrow(Changed::new);
    ReadResult result = runner.drilldown(card, details, actor);
    requireCurrentBoardVersion(board);
    audit.record(actor, "DATASET_DASHBOARD_CARD_DETAIL_READ", String.valueOf(cardId), "rows=" + result.rows().size());
    return result;
  }

  private void requireCurrentBoardVersion(Dashboard board) {
    if (readable(board.getId()).getVersion() != board.getVersion()) throw new Changed();
  }

  private List<Completion> executeCards(List<DashboardCard> rows, String actor) {
    TenantContext.Snapshot snapshot = TenantContext.snapshot();
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(refreshTimeoutSeconds);
    List<FutureTask<Completion>> futures = new ArrayList<>(rows.size());
    try {
      for (DashboardCard card : rows) futures.add(submitCard(() -> runOne(card, snapshot, authentication, actor), deadline));
      return collectWithinDeadline(rows, futures, deadline);
    } finally {
      for (FutureTask<Completion> future : futures) abandon(future);
    }
  }

  /** The card's budget starts on a worker, while time waiting for a worker counts toward the refresh. */
  private FutureTask<Completion> submitCard(Callable<Completion> work, long refreshDeadline) {
    var task = new FutureTask<Completion>(work) {
      private long deadline;

      @Override public void run() {
        if (isDone()) return;
        long now = System.nanoTime();
        long remaining = Math.min(refreshDeadline - now, TimeUnit.SECONDS.toNanos(cardTimeoutSeconds));
        if (remaining <= 0) {
          cancel(false);
          return;
        }
        deadline = now + remaining;
        ScheduledFuture<?> timeout;
        try {
          timeout = deadlines.schedule(() -> { cancel(true); }, deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException stopping) {
          cancel(false);
          return;
        }
        try {
          super.run();
        } finally {
          timeout.cancel(false);
        }
      }

      @Override protected void set(Completion result) {
        // Discard a late completion even if the timer has not run yet.
        if (System.nanoTime() - deadline >= 0) cancel(false);
        else super.set(result);
      }
    };
    pool.execute(task);
    return task;
  }

  private List<Completion> collectWithinDeadline(List<DashboardCard> rows, List<FutureTask<Completion>> futures, long deadline) {
    List<Completion> results = new ArrayList<>(rows.size());
    for (int i = 0; i < futures.size(); i++) {
      FutureTask<Completion> future = futures.get(i);
      DashboardCard card = rows.get(i);
      long remaining = Math.max(0, deadline - System.nanoTime());
      try {
        results.add(future.get(remaining, TimeUnit.NANOSECONDS));
      } catch (TimeoutException | CancellationException abandoned) {
        abandon(future);
        results.add(timeoutResult(card));
      } catch (ExecutionException broken) {
        results.add(withoutResult(card, CardStatus.FAILED, "看板刷新中断", null));
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
        for (int rest = i; rest < rows.size(); rest++) results.add(timeoutResult(rows.get(rest)));
        break;
      }
    }
    return results;
  }

  private void abandon(FutureTask<Completion> future) {
    if (future.cancel(true)) pool.remove(future);
  }

  private Completion timeoutResult(DashboardCard card) {
    return withoutResult(card, CardStatus.TIMEOUT,
        "卡片执行或看板刷新已达到时间上限。查询结果未知，不代表远端已取消", null);
  }

  private static Completion withoutResult(DashboardCard card, CardStatus status, String reason, Long version) {
    return new Completion(new CardResult(card.getId(), card.getPosition(), status, null, reason, version));
  }

  /** One-click upgrade of a drifted card: re-validates params and view against the current definition, then re-pins. */
  @Transactional
  public View revalidateCard(long boardId, long cardId, String actor) {
    Dashboard board = locked(boardId);
    access.requireBoardEditable(board);
    DashboardCard card = cards.findByTenantIdAndIdAndDashboardId(TenantContext.require(), cardId, boardId)
        .orElseThrow(() -> new IllegalArgumentException("卡片不存在"));
    DatasetQuestion question = questions.findByTenantIdAndId(TenantContext.require(), card.getQuestionId())
        .orElseThrow(() -> new IllegalArgumentException("引用的查询已删除，请移除该卡片"));
    access.requireReadable(question, definition(question));
    PreviewRequest merged = DashboardCardParamsContract.merge(definition(question), params(card));
    DashboardCardParamsContract.validate(merged, params(card));
    QuestionVisualizationContract.validate(merged.aggregation(), visualization(card));
    ExecutionStamp stamp = planner.prepare(question.getDatasetId(), merged).summary().stamp();
    card.setQuestionVersion(question.getVersion());
    card.setStampJson(json.write(stamp));
    Instant updatedAt = Instant.now();
    card.setUpdatedBy(access.user().getId()); card.setUpdatedAt(updatedAt);
    cards.save(card);
    board.setUpdatedAt(updatedAt);
    boards.saveAndFlush(board);
    audit.record(actor, "DATASET_DASHBOARD_CARD_REVALIDATED", String.valueOf(cardId), "version=" + question.getVersion());
    return view(board, true);
  }

  private Completion runOne(DashboardCard card, TenantContext.Snapshot snapshot, Authentication authentication, String actor) {
    snapshot.restore();
    SecurityContextHolder.getContext().setAuthentication(authentication);
    try {
      long tenant = TenantContext.require();
      Optional<DatasetQuestion> resolved = questions.findByTenantIdAndId(tenant, card.getQuestionId());
      if (resolved.isEmpty()) return withoutResult(card, CardStatus.DELETED, "引用的查询已删除", null);
      DatasetQuestion question = resolved.get();
      try { access.requireReadable(question, DashboardCardParamsContract.merge(definition(question), params(card))); }
      catch (AccessDeniedException denied) { return withoutResult(card, CardStatus.FORBIDDEN, null, null); }
      if (question.getVersion() != card.getQuestionVersion())
        return withoutResult(card, CardStatus.DRIFTED, "查询已更新，需重新校验卡片", question.getVersion());
      try {
        var read = runner.run(question, card, actor);
        return new Completion(new CardResult(card.getId(), card.getPosition(), CardStatus.OK, read.result(), null, question.getVersion()), read.projection());
      } catch (AccessDeniedException denied) {
        return withoutResult(card, CardStatus.FORBIDDEN, null, null);
      } catch (SourceReadFailure failure) {
        CardStatus status = failure.reason() == SourceReadFailure.Reason.TIMEOUT ? CardStatus.TIMEOUT : CardStatus.FAILED;
        return withoutResult(card, status, failure.getMessage(), question.getVersion());
      } catch (IllegalStateException drifted) {
        return withoutResult(card, CardStatus.DRIFTED, drifted.getMessage(), question.getVersion());
      } catch (Exception failure) {
        String reason = failure instanceof IllegalArgumentException || failure instanceof IllegalStateException
            ? failure.getMessage() : "卡片查询执行失败";
        return withoutResult(card, CardStatus.FAILED, reason, question.getVersion());
      }
    } finally {
      TenantContext.clear();
      SecurityContextHolder.clearContext();
    }
  }

  private void replaceCards(Dashboard board, List<CardForm> forms) {
    long tenant = TenantContext.require(), me = access.user().getId();
    Map<Long, DatasetQuestion> pinned = new HashMap<>();
    forms.stream().map(CardForm::questionId).distinct().sorted().forEach(id ->
        pinned.put(id, questions.lock(tenant, id)
            .orElseThrow(() -> new IllegalArgumentException("卡片引用的查询不存在"))));
    cards.deleteByTenantIdAndDashboardId(tenant, board.getId());
    cards.flush();
    int position = 0;
    for (CardForm form : forms) {
      DatasetQuestion question = pinned.get(form.questionId());
      if (question.getGameId() != board.getGameId()) throw new IllegalArgumentException("卡片引用的查询属于其他游戏");
      access.requireReadable(question, definition(question));
      CardParams params = form.params();
      PreviewRequest merged = DashboardCardParamsContract.merge(definition(question), params);
      DashboardCardParamsContract.validate(merged, params);
      QuestionVisualizationContract.validate(merged.aggregation(), form.visualization());
      ExecutionStamp stamp = planner.prepare(question.getDatasetId(), merged).summary().stamp();
      String paramsJson = json.write(params);
      if (paramsJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 2000)
        throw new IllegalArgumentException("卡片参数超过 2 KB，请减少覆盖项");
      DashboardCard card = new DashboardCard();
      card.setTenantId(tenant); card.setDashboardId(board.getId()); card.setQuestionId(question.getId());
      card.setQuestionVersion(question.getVersion()); card.setTitle(form.title().trim());
      card.setParamsJson(paramsJson); card.setStampJson(json.write(stamp));
      card.setView(form.visualization().view()); card.setGroupField(form.visualization().group());
      card.setMetricField(form.visualization().metric());
      card.setPosition(position++); card.setUpdatedBy(me); card.setUpdatedAt(Instant.now());
      cards.save(card);
    }
    cards.flush();
  }

  private Dashboard readable(long id) {
    Dashboard board = boards.findByTenantIdAndId(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("看板不存在"));
    scopes.game(board.getGameId());
    requireReadable(board);
    return board;
  }

  private Dashboard locked(long id) {
    Dashboard board = boards.lock(TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("看板不存在"));
    scopes.game(board.getGameId());
    return board;
  }

  private void requireReadable(Dashboard board) { access.requireBoardReadable(board); }

  private void requireVersion(Dashboard board, long version) {
    if (board.getVersion() != version) throw new IllegalStateException("保存的看板已被修改，请刷新后重试");
  }

  private View view(Dashboard board, boolean withCards) {
    long tenant = TenantContext.require();
    boolean editable = access.boardEditable(board);
    List<CardView> cardViews = withCards ? cards.findByTenantIdAndDashboardIdOrderByPositionAscIdAsc(tenant, board.getId())
        .stream().map(this::viewCard).toList() : null;
    return new View(board.getId(), board.getGameId(), board.getName(), board.getDescription(), access.ownerName(board.getOwnerId()),
        Visibility.valueOf(board.getVisibility()), board.getTeamId(), board.getVersion(), editable, cardViews, board.getUpdatedAt());
  }

  /**
   * Disclosure is decided per card and per viewer, exactly as refresh decides executability:
   * editing a board never grants the right to read its cards' queries. Unreadable cards and cards
   * whose question is gone become safe placeholders where every name, field, id and parameter is
   * null — no title, no question name, no filter values, nothing inferable.
   */
  private CardView viewCard(DashboardCard card) {
    Optional<DatasetQuestion> resolved = questions.findByTenantIdAndId(TenantContext.require(), card.getQuestionId());
    if (resolved.isEmpty())
      return new CardView(card.getId(), card.getPosition(), CardState.DELETED, null, null, null, null, null, null, null, null);
    DatasetQuestion question = resolved.get();
    if (!canRead(question, card))
      return new CardView(card.getId(), card.getPosition(), CardState.FORBIDDEN, null, null, null, null, null, null, null, null);
    Map<String, String> labels = card.getQuestionVersion() == question.getVersion()
        ? QuestionPresentations.read(question, json).metricLabels() : Map.of();
    return new CardView(card.getId(), card.getPosition(), CardState.READABLE, card.getTitle(), question.getId(),
        card.getQuestionVersion(), question.getName(), visualization(card), params(card), question.getVersion(), labels);
  }

  private boolean canRead(DatasetQuestion question, DashboardCard card) {
    try { access.requireReadable(question, DashboardCardParamsContract.merge(definition(question), params(card))); return true; }
    catch (AccessDeniedException | IllegalArgumentException ignored) { return false; }
  }

  private PreviewRequest definition(DatasetQuestion question) { return json.read(question.getDefinitionJson(), PreviewRequest.class); }

  private CardParams params(DashboardCard card) { return json.read(card.getParamsJson(), CardParams.class); }

  private QuestionContract.Visualization visualization(DashboardCard card) {
    return new QuestionContract.Visualization(card.getView(), card.getGroupField(), card.getMetricField());
  }

  @jakarta.annotation.PreDestroy
  void shutdown() {
    for (Runnable queued : pool.shutdownNow()) ((FutureTask<?>) queued).cancel(false);
    deadlines.shutdownNow();
  }
}
