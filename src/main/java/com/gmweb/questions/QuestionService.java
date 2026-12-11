package com.gmweb.questions;

import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.questions.QuestionContract.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class QuestionService {
  private final DatasetQuestionRepository questions;
  private final QuestionFavoriteRepository favorites;
  private final QuestionVisualizationRepository visualizations;
  private final DashboardCardRepository cards;
  private final QuestionAccess access;
  private final DatasetCatalogService datasets;
  private final DatasetQueryPlanner planner;
  private final DatasetQueryService executor;
  private final RoutingContextService scopes;
  private final RoutingJson json;
  private final AuditService audit;
  private final QuestionWriteReceipts receipts;
  private final QuestionLifecycle lifecycle;
  private final long maxSaveVersion;
  public QuestionService(DatasetQuestionRepository questions, QuestionFavoriteRepository favorites,
      QuestionVisualizationRepository visualizations, DashboardCardRepository cards, QuestionAccess access,
      DatasetCatalogService datasets, DatasetQueryPlanner planner, DatasetQueryService executor, RoutingContextService scopes,
      RoutingJson json, AuditService audit, QuestionWriteReceipts receipts, QuestionLifecycle lifecycle,
      @Value("${app.data-platform.query.max-save-version:${DATA_PLATFORM_QUERY_MAX_SAVE_VERSION:"
          + DatasetQueryPlanner.NESTED_GROUP_VERSION + "}}") long maxSaveVersion) {
    this.questions = questions; this.favorites = favorites; this.visualizations = visualizations; this.cards = cards;
    this.access = access; this.datasets = datasets; this.planner = planner; this.executor = executor;
    this.scopes = scopes; this.json = json; this.audit = audit; this.receipts = receipts; this.lifecycle = lifecycle;
    if (maxSaveVersion < 0) throw new IllegalArgumentException("查询定义保存版本上限不能为负数");
    this.maxSaveVersion = maxSaveVersion;
  }
  private static final int DIRECTORY_PAGE = 30;
  private static final PageRequest DIRECTORY_BATCH = PageRequest.of(0, DIRECTORY_PAGE + 1);
  private record DefinitionKey(long dataset, String definition) {}
  private record CatalogPage(List<DatasetQuestion> items, boolean hasMore) {}

  public List<Long> visibleGames() {
    var viewer = access.directoryViewer();
    return questions.visibleGames(TenantContext.require(), viewer.userId(), viewer.administrator());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 10)
  public Catalog list(long game, String search, int page, boolean favoriteOnly, Instant beforeTime, Long beforeId) {
    CatalogPage found = catalogPage(game, search, page, favoriteOnly, null, beforeTime, beforeId, true);
    return new Catalog(found.items().stream().map(this::view).toList(), page, found.hasMore());
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 10)
  public Directory directory(long game, String search, int page, boolean favoriteOnly, Visibility visibility,
      Instant beforeTime, Long beforeId) {
    CatalogPage found = catalogPage(game, search, page, favoriteOnly, visibility, beforeTime, beforeId, false);
    long viewer = access.user().getId();
    Map<DefinitionKey, Optional<Kind>> kinds = new HashMap<>();
    return new Directory(found.items().stream().map(question -> summary(question, viewer,
        kinds.computeIfAbsent(definitionKey(question), unused -> availableKind(question)).orElse(null))).toList(),
        page, found.hasMore());
  }

  private CatalogPage catalogPage(long game, String search, int page, boolean favoriteOnly, Visibility visibility,
      Instant beforeTime, Long beforeId, boolean requireData) {
    scopes.game(game);
    var viewer = access.directoryViewer();
    if (page < 0 || page > 10000 || search.length() > 160) throw new IllegalArgumentException("查询目录参数超出限制");
    if ((beforeTime == null) != (beforeId == null) || (beforeId != null && beforeId < 1))
      throw new IllegalArgumentException("查询目录翻页位置无效");
    long tenant = TenantContext.require();
    int skip = beforeId == null ? page * DIRECTORY_PAGE : 0;
    String pattern = "%" + search.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    String visibilityName = visibility == null ? null : visibility.name();
    List<DatasetQuestion> items = new ArrayList<>();
    long start = System.nanoTime();
    while (true) {
      var batch = questions.catalog(tenant, game, pattern, visibilityName, favoriteOnly, viewer.userId(),
          viewer.administrator(), beforeTime, beforeId, DIRECTORY_BATCH);
      // Only identical definitions within this batch and this caller's authorization snapshot share a decision.
      Map<DefinitionKey, Boolean> decisions = new HashMap<>();
      for (var question : batch) {
        if (System.nanoTime() - start > java.util.concurrent.TimeUnit.SECONDS.toNanos(8))
          throw new IllegalArgumentException("查询目录超出读取预算，请缩小名称范围");
        if (requireData && !decisions.computeIfAbsent(definitionKey(question), unused -> availableKind(question).isPresent())) continue;
        if (skip > 0) { skip--; continue; }
        if (items.size() == DIRECTORY_PAGE) return new CatalogPage(items, true);
        items.add(question);
      }
      if (batch.size() < DIRECTORY_BATCH.getPageSize()) return new CatalogPage(items, false);
      var last = batch.get(batch.size() - 1);
      beforeTime = last.getUpdatedAt();
      beforeId = last.getId();
    }
  }
  private DefinitionKey definitionKey(DatasetQuestion question) {
    return new DefinitionKey(question.getDatasetId(), question.getDefinitionJson());
  }
  private Optional<Kind> availableKind(DatasetQuestion question) {
    try {
      var definition = definition(question);
      access.requireDefinitionReadable(question, definition);
      return Optional.of(definition.aggregation() == null ? Kind.DETAIL : Kind.AGGREGATE);
    } catch (AccessDeniedException | IllegalArgumentException | IllegalStateException unavailable) {
      return Optional.empty();
    }
  }
  private DirectoryItem summary(DatasetQuestion question, long viewer, Kind kind) {
    return new DirectoryItem(question.getId(), question.getName(), access.ownerName(question.getOwnerId()),
        Visibility.valueOf(question.getVisibility()), question.getVersion(), isFavorite(question.getId(), viewer),
        kind, kind != null, question.getUpdatedAt());
  }
  public ManagedView managed(long id) { return managed(visible(id)); }
  private ManagedView managed(DatasetQuestion question) {
    Kind kind = availableKind(question).orElse(null);
    boolean editable = access.editable(question);
    return new ManagedView(summary(question, access.user().getId(), kind), kind == null ? null : view(question),
        editable, editable ? question.getTeamId() : null, question.getGameId());
  }
  public View get(long id) { return view(readable(id)); }
  public View get(long id, long version) {
    DatasetQuestion question = readable(id);
    requireVersion(question, version);
    return view(question);
  }
  @Transactional(propagation = Propagation.MANDATORY,
      noRollbackFor = {AccessDeniedException.class, IllegalArgumentException.class, IllegalStateException.class})
  public View getForExportAdmission(long id, long version) {
    DatasetQuestion question = locked(id);
    access.requireReadable(question, definition(question));
    requireVersion(question, version);
    return view(question);
  }

  public void requireExportVisibility(long id, long game) {
    scopes.game(game);
    var anchor = questions.findByTenantIdAndId(TenantContext.require(), id)
        .map(question -> new QuestionLifecycle.VisibilityAnchor(question.getGameId(), question.getOwnerId(),
            question.getVisibility(), question.getTeamId()))
        .or(() -> lifecycle.retired(id))
        .filter(visibility -> visibility.game() == game)
        .orElseThrow(() -> new AccessDeniedException("导出引用的查询不可用"));
    access.requireQuestionVisible(anchor);
  }
  public void checkVersion(long id, long version) { requireVersion(readable(id), version); }

  /**
   * H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION (R1): minimal pure snapshot port for a consumer that must plan from a
   * saved dataset query without reading any data. One repository lookup, then the accepted readability gate
   * (tenant row lookup + {@link QuestionAccess#requireReadable}: private/team/project sharing, game boundary,
   * dataset grant and field policy) and the row-version check - all against the <em>same</em> loaded row, so a
   * version can never be verified and then used with newer content.
   *
   * <p>Never runs, publishes or previews the query: {@link #run} and the read executor are not touched, no
   * physical object is derived and no external data source is contacted. The caller's {@code version} is boxed on
   * purpose: a missing version is an explicit refusal instead of a primitive default {@code 0} that would silently
   * stand for "the first save".</p>
   */
  public SavedQuerySnapshot snapshot(long id, Long version) {
    return snapshotForRun(id, version, Map.of());
  }

  /** Prepares a continuous read using the parameters permitted by the selected saved version. */
  public SavedQuerySnapshot snapshotForRun(long id, Long version, Map<String, Object> parameters) {
    if (version == null || version < 0) throw new IllegalArgumentException("必须显式指定保存查询的版本");
    DatasetQuestion question = readable(id);
    requireVersion(question, version);
    return snapshot(question, bindParameters(question, parameters));
  }

  /** Checks the stored reference for a page release worker. Page data is still run as the viewer. */
  public SavedQuerySnapshot releaseSnapshot(long id, long version) {
    DatasetQuestion question = questions.findByTenantIdAndId(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("页面引用的查询不可用"));
    if (question.getVersion() != version)
      throw new com.gmweb.web.OperationConflictException("页面引用的查询版本已变更，请重新选择查询");
    return snapshot(question, definition(question));
  }

  private SavedQuerySnapshot snapshot(DatasetQuestion question, PreviewRequest request) {
    return new SavedQuerySnapshot(question.getId(), question.getVersion(), question.getDatasetId(),
        question.getGameId(), request, stamp(question));
  }

  public List<TeamOption> teams(long game) { scopes.game(game); return access.availableTeams(game); }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public View save(Long id, Form form, String key, String actor) {
    access.requireManage();
    if (id != null && form.version() == null) throw new IllegalArgumentException("更新查询时必须指定保存版本");
    var ticket = receipts.begin(access.user().getId(), key, id == null ? "DATASET_QUESTION_CREATE" : "DATASET_QUESTION_UPDATE", id, form);
    if (ticket != null && ticket.previous().isPresent()) {
      DatasetQuestion saved = readable(ticket.previous().get());
      access.requireEditable(saved);
      return view(saved);
    }
    var dataset = datasets.require(form.datasetId());
    datasets.lock(dataset.getId());
    DatasetQuestion question = id == null ? new DatasetQuestion() : locked(id);
    if (id != null) {
      access.requireEditable(question); requireVersion(question, form.version());
      if (question.getGameId() != dataset.getGameId()) throw new IllegalArgumentException("查询不能移动到其他游戏，请在目标游戏另建查询");
    }
    View saved = save(question, form, dataset.getGameId(), actor);
    receipts.complete(ticket, saved.id());
    return saved;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public View copy(long id, Copy form, String key, String actor) {
    access.requireManage();
    if (key == null) throw new IllegalArgumentException("复制查询需要请求标识");
    var ticket = receipts.begin(access.user().getId(), key, "DATASET_QUESTION_COPY", id, form);
    if (ticket.previous().isPresent()) {
      readable(id);
      DatasetQuestion saved = readable(ticket.previous().get());
      access.requireEditable(saved);
      return view(saved);
    }
    long dataset = questions.sourceDataset(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("查询不存在"));
    datasets.lock(dataset);
    DatasetQuestion source = locked(id);
    var definition = definition(source);
    access.requireReadable(source, definition);
    if (source.getDatasetId() != dataset) throw new QuestionVersionConflictException();
    requireVersion(source, form.version());
    View original = view(source);
    Visualization preferred = validDefault(definition, original.visualization());
    if (preferred == null && original.sharedVisualization() != null)
      preferred = validDefault(definition, original.sharedVisualization().config());
    var copy = new Form(form.name(), source.getDescription(), source.getDatasetId(), definition, Visibility.PRIVATE,
        null, null, presentation(source), preferred);
    View saved = save(new DatasetQuestion(), copy, source.getGameId(), actor);
    receipts.complete(ticket, saved.id());
    return saved;
  }

  private Visualization validDefault(PreviewRequest definition, Visualization preferred) {
    if (preferred == null) return null;
    try {
      QuestionVisualizationContract.validate(definition.aggregation(), preferred);
      return preferred;
    } catch (IllegalArgumentException obsolete) {
      return null;
    }
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ManagedView share(long id, Sharing form, String actor) {
    DatasetQuestion question = locked(id);
    access.requireEditable(question);
    requireVersion(question, form.version());
    if (form.visibility() != Visibility.PRIVATE) access.requireDefinitionReadable(question, definition(question));
    access.validateSharing(form.visibility(), form.teamId(), question.getGameId());
    if (!form.visibility().name().equals(question.getVisibility()) || !Objects.equals(form.teamId(), question.getTeamId())) {
      question.setVisibility(form.visibility().name());
      question.setTeamId(form.teamId());
      question.setUpdatedAt(Instant.now());
      questions.flush();
      audit.record(actor, "DATASET_QUESTION_SHARING_CHANGED", Long.toString(id),
          "version=" + question.getVersion() + ",visibility=" + question.getVisibility());
    }
    return managed(question);
  }

  private View save(DatasetQuestion question, Form form, long game, String actor) {
    access.validateSharing(form.visibility(), form.teamId(), game);
    PreviewPlan plan = planner.prepare(form.datasetId(), form.definition()).summary();
    if (plan.stamp().queryDefinitionVersion() > maxSaveVersion)
      throw new IllegalStateException("当前发布阶段暂不能保存此查询配置，请待所有节点升级后重试");
    Presentation presentation = presentationForSave(question, form);
    if (form.defaultView() != null) QuestionVisualizationContract.validate(form.definition().aggregation(), form.defaultView());
    String definition = json.write(form.definition());
    if (definition.getBytes(StandardCharsets.UTF_8).length > 32000) throw new IllegalArgumentException("查询配置超过 32 KB，请减少条件或候选值");
    question.setTenantId(TenantContext.require()); question.setGameId(game); question.setDatasetId(form.datasetId());
    if (question.getId() == null) question.setOwnerId(access.user().getId());
    question.setName(form.name().trim()); question.setDescription(form.description());
    question.setVisibility(form.visibility().name()); question.setTeamId(form.teamId());
    question.setPresentationJson(presentation.equals(QuestionPresentations.EMPTY) ? null : json.write(presentation));
    question.setDefinitionJson(definition); question.setStampJson(json.write(plan.stamp())); question.setUpdatedAt(Instant.now());
    DatasetQuestion saved = questions.saveAndFlush(question);
    if (form.defaultView() != null) {
      upsertVisualization(saved.getId(), access.user().getId(), form.defaultView());
      audit.record(actor, "DATASET_QUESTION_VISUALIZATION_SAVED", String.valueOf(saved.getId()), "view=" + form.defaultView().view());
    }
    audit.record(actor, "DATASET_QUESTION_SAVED", String.valueOf(saved.getId()), "version=" + saved.getVersion() + ",visibility=" + saved.getVisibility());
    return view(saved);
  }
  public PlanReview plan(long id) {
    DatasetQuestion question = readable(id);
    PreviewPlan current = planner.prepare(question.getDatasetId(), definition(question)).summary();
    return new PlanReview(current, !stamp(question).equals(current.stamp()));
  }
  public ReadResult run(long id, long version, String actor) {
    return run(id, version, Map.of(), actor);
  }

  public ReadResult run(long id, long version, Map<String, Object> filterValues, String actor) {
    DatasetQuestion question = readable(id); requireVersion(question, version);
    return execute(question, filterValues, actor);
  }

  public ReadResult runWithParameters(long id, long version, Map<String, Object> parameters, String actor) {
    DatasetQuestion question = readable(id);
    requireVersion(question, version);
    return execute(question, bindParameters(question, parameters), actor);
  }

  public ReadResult drilldown(long id, GroupDetails details, String actor) {
    DatasetQuestion question = readable(id);
    requireVersion(question, details.version());
    var request = bindParameters(question, details.parameters());
    var result = executor.drilldown(question.getDatasetId(), request, stamp(question), details.group(), details.drilldownToken(), actor);
    requireVersion(readable(id), details.version());
    return result;
  }

  public PreviewRequest bindParameters(View question, Map<String, Object> values) {
    return bindParameters(question.datasetId(), question.definition(), question.presentation(), values);
  }

  private PreviewRequest bindParameters(DatasetQuestion question, Map<String, Object> parameters) {
    var definition = definition(question);
    return parameters.isEmpty()
        ? definition
        : bindParameters(question.getDatasetId(), definition, presentation(question), parameters);
  }

  private PreviewRequest bindParameters(long datasetId, PreviewRequest definition, Presentation presentation,
      Map<String, Object> parameters) {
    if (parameters.isEmpty()) return definition;
    if (presentation == null || !presentation.runParameters().containsAll(parameters.keySet()))
      throw new IllegalArgumentException("运行参数未在当前保存查询中开放");
    var fields = datasets.view(datasets.require(datasetId)).fields();
    parameters.forEach((key, value) -> QuerySafety.value(QuerySafety.field(fields, key), value));
    PageQueryFilters.requireBindable(definition, parameters.keySet());
    return DashboardCardParamsContract.merge(definition, new DashboardContract.CardParams(parameters, null));
  }

  private ReadResult execute(DatasetQuestion question, Map<String, Object> filterValues, String actor) {
    PreviewRequest definition = definition(question);
    PageQueryFilters.requireBindable(definition, filterValues.keySet());
    PreviewRequest request = DashboardCardParamsContract.merge(definition, new DashboardContract.CardParams(filterValues, null));
    return execute(question, request, actor);
  }

  private ReadResult execute(DatasetQuestion question, PreviewRequest request, String actor) {
    long id = question.getId(), version = question.getVersion();
    ReadResult result = executor.readPinned(question.getDatasetId(), request, stamp(question), actor);
    // A change to sharing or the saved definition during the read must invalidate the response.
    requireVersion(readable(id), version);
    audit.record(actor, "DATASET_QUESTION_RUN", String.valueOf(id), "version=" + version + ",rows=" + result.rows().size() + ",truncated=" + result.truncated());
    return result;
  }
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(long id, long version, String actor) {
    DatasetQuestion question = locked(id); access.requireEditable(question); requireVersion(question, version);
    DashboardContract.QuestionReferences references = countReferences(id);
    if (references.hasAny()) throw new IllegalArgumentException("查询仍被 " + references.summary()
        + " 引用，请先移除看板卡片或暂停活动计划");
    lifecycle.retire(question);
    questions.delete(question);
    audit.record(actor, "DATASET_QUESTION_DELETED", String.valueOf(id), "version=" + version);
  }
  /** Real reference counts of a saved question; delete protection and the UI preview share this truth. */
  public DashboardContract.QuestionReferences references(long id) {
    access.requireEditable(readable(id));
    return countReferences(id);
  }
  private DashboardContract.QuestionReferences countReferences(long id) {
    long tenant = TenantContext.require();
    return new DashboardContract.QuestionReferences(cards.countDashboardsByQuestion(tenant, id),
        cards.countByTenantIdAndQuestionId(tenant, id), lifecycle.activeSchedules(id));
  }
  @Transactional public void favorite(long id, boolean enabled) {
    DatasetQuestion question = locked(id); access.requireReadable(question, definition(question));
    long user = access.user().getId(), tenant = TenantContext.require();
    var existing = favorites.findByTenantIdAndQuestionIdAndUserId(tenant, id, user);
    if (!enabled) existing.ifPresent(favorites::delete);
    else if (existing.isEmpty()) {
      QuestionFavorite favorite = new QuestionFavorite(); favorite.setTenantId(tenant); favorite.setQuestionId(id); favorite.setUserId(user);
      favorites.save(favorite);
    }
  }
  /** Saves the caller's personal default view for the question. Never touches the question row or its version. */
  @Transactional public View saveVisualization(long id, QuestionContract.Visualization form, String actor) {
    DatasetQuestion question = locked(id);
    PreviewRequest definition = definition(question);
    access.requireReadable(question, definition);
    QuestionVisualizationContract.validate(definition.aggregation(), form);
    upsertVisualization(question.getId(), access.user().getId(), form);
    audit.record(actor, "DATASET_QUESTION_VISUALIZATION_SAVED", String.valueOf(id), "view=" + form.view());
    return view(question);
  }
  /** Publishes the given view as the question-level shared default anyone may adopt. Last write wins. */
  @Transactional public View shareVisualization(long id, QuestionContract.Visualization form, String actor) {
    DatasetQuestion question = locked(id);
    PreviewRequest definition = definition(question);
    access.requireReadable(question, definition);
    QuestionVisualizationContract.validate(definition.aggregation(), form);
    upsertVisualization(question.getId(), QuestionVisualization.SHARED_OWNER, form);
    audit.record(actor, "DATASET_QUESTION_VISUALIZATION_SHARED", String.valueOf(id), "view=" + form.view());
    return view(question);
  }
  private void upsertVisualization(long questionId, long ownerId, QuestionContract.Visualization form) {
    long tenant = TenantContext.require();
    QuestionVisualization row = visualizations.findByTenantIdAndQuestionIdAndUserId(tenant, questionId, ownerId)
        .orElseGet(() -> {
          QuestionVisualization fresh = new QuestionVisualization();
          fresh.setTenantId(tenant); fresh.setQuestionId(questionId); fresh.setUserId(ownerId);
          return fresh;
        });
    row.setView(form.view()); row.setGroupField(form.group()); row.setMetricField(form.metric());
    row.setUpdatedBy(access.user().getId()); row.setUpdatedAt(Instant.now());
    visualizations.saveAndFlush(row);
  }
  private DatasetQuestion readable(long id) {
    DatasetQuestion question = visible(id);
    access.requireDefinitionReadable(question, definition(question));
    return question;
  }
  private DatasetQuestion visible(long id) {
    DatasetQuestion question = questions.findByTenantIdAndId(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("查询不存在"));
    scopes.game(question.getGameId());
    access.requireQuestionVisible(question);
    return question;
  }
  private DatasetQuestion locked(long id) {
    DatasetQuestion question = questions.lock(TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("查询不存在"));
    scopes.game(question.getGameId());
    return question;
  }
  private PreviewRequest definition(DatasetQuestion question) { return json.read(question.getDefinitionJson(), PreviewRequest.class); }
  private Presentation presentation(DatasetQuestion question) {
    return QuestionPresentations.read(question, json);
  }
  private Presentation presentationForSave(DatasetQuestion question, Form form) {
    if (form.presentation() != null) return QuestionPresentations.validate(form.presentation(), form.definition());
    Presentation existing = presentation(question);
    return existing.equals(QuestionPresentations.EMPTY) ? existing
        : QuestionPresentations.retain(existing, definition(question), form.definition());
  }
  private ExecutionStamp stamp(DatasetQuestion question) { return json.read(question.getStampJson(), ExecutionStamp.class); }
  private void requireVersion(DatasetQuestion question, long version) {
    if (question.getVersion() != version) throw new QuestionVersionConflictException();
  }
  private View view(DatasetQuestion question) {
    long tenant = TenantContext.require(), me = access.user().getId();
    var personal = visualizations.findByTenantIdAndQuestionIdAndUserId(tenant, question.getId(), me).orElse(null);
    var shared = visualizations.findByTenantIdAndQuestionIdAndUserId(tenant, question.getId(), QuestionVisualization.SHARED_OWNER).orElse(null);
    return new View(question.getId(), question.getGameId(), question.getDatasetId(), question.getName(), question.getDescription(),
        access.ownerName(question.getOwnerId()), Visibility.valueOf(question.getVisibility()), question.getTeamId(), definition(question), stamp(question),
        question.getVersion(), access.editable(question), isFavorite(question.getId(), me),
        personal == null ? null : new QuestionContract.Visualization(personal.getView(), personal.getGroupField(), personal.getMetricField()),
        shared == null ? null : new QuestionContract.SharedVisualization(
            new QuestionContract.Visualization(shared.getView(), shared.getGroupField(), shared.getMetricField()),
            access.ownerName(shared.getUpdatedBy()), shared.getUpdatedAt()),
        presentation(question), question.getUpdatedAt());
  }
  private boolean isFavorite(long id, long user) {
    return favorites.findByTenantIdAndQuestionIdAndUserId(TenantContext.require(), id, user).isPresent();
  }
}
