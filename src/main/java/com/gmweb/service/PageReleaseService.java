package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ConfigRevision;
import com.gmweb.model.PageDefinition;
import com.gmweb.model.PagePublication;
import com.gmweb.repo.ConfigRevisionRepository;
import com.gmweb.repo.PageDefinitionRepository;
import com.gmweb.repo.PagePublicationRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Draft writes and runtime publication use the same tenant-bound revision history. */
@Service
public class PageReleaseService {
  public static final String KIND = "page-definitions";
  private static final Set<String> EDITABLE = Set.of("id", "version", "pageKey", "moduleKey", "name", "route", "configJson", "enabled");
  private final PageDefinitionRepository pages;
  private final PagePublicationRepository publications;
  private final ConfigRevisionRepository revisions;
  private final PageSchemaValidator schema;
  private final ObjectMapper mapper;
  private final AuditService audit;

  public PageReleaseService(PageDefinitionRepository pages, PagePublicationRepository publications,
      ConfigRevisionRepository revisions, PageSchemaValidator schema, ObjectMapper mapper, AuditService audit) {
    this.pages = pages;
    this.publications = publications;
    this.revisions = revisions;
    this.schema = schema;
    this.mapper = mapper;
    this.audit = audit;
  }

  @Transactional
  public PageDefinition save(Long id, Map<String, Object> input, String actor) {
    if (input == null || !EDITABLE.containsAll(input.keySet())) throw new IllegalArgumentException("页面草稿包含未知或受保护的属性");
    if (input.containsKey("id") && !Objects.equals(Objects.toString(input.get("id"), ""), Objects.toString(id, "")))
      throw new IllegalArgumentException("页面标识不能修改");
    PageDefinition page = id == null ? new PageDefinition() : lock(id);
    if (input.containsKey("version")) requireVersion(page, exactVersion(input.get("version")));
    page.setTenantId(TenantContext.require());
    preserveLegacyPublication(page, actor);
    PageContent draft = new PageContent(text(input, "pageKey", page.getPageKey()), text(input, "moduleKey", page.getModuleKey()),
        text(input, "name", page.getName()), text(input, "route", page.getRoute()), text(input, "configJson", page.getConfigJson()));
    validate(draft, page, false);
    draft.apply(page);
    if (input.containsKey("enabled")) {
      if (!(input.get("enabled") instanceof Boolean enabled)) throw new IllegalArgumentException("页面启用状态无效");
      if (enabled && !page.isEnabled()) requireRouteOwner(page, activeRoute(page));
      page.setEnabled(enabled);
    }
    if (id == null) pages.save(page);
    saveDraftRevision(page, draft, actor, null);
    audit.record(actor, id == null ? "CONFIG_CREATE" : "CONFIG_UPDATE", target(page), "version=" + page.getVersion());
    return page;
  }

  @Transactional
  public PageDefinition publish(long id, Long expectedVersion, String actor, Long commandId) {
    PageDefinition page = lock(id);
    if (alreadyApplied(page, commandId)) return page;
    requireVersion(page, expectedVersion);
    PageContent draft = PageContent.of(page);
    validate(draft, page, true);
    publish(page, draft, actor, commandId);
    audit.record(actor, "CONFIG_PUBLISH", target(page), "revision=" + page.getActiveRevision());
    return page;
  }

  private boolean alreadyApplied(PageDefinition page, Long commandId) {
    return commandId != null && revisions.existsByTenantIdAndResourceKindAndResourceIdAndPageReleaseCommandId(
        page.getTenantId(), KIND, page.getId(), commandId);
  }

  @Transactional
  public PageDefinition rollback(long id, long revision, Long expectedVersion, String actor, Long commandId) {
    PageDefinition page = lock(id);
    if (alreadyApplied(page, commandId)) return page;
    requireVersion(page, expectedVersion);
    ConfigRevision saved = revisions.findByTenantIdAndResourceKindAndResourceIdAndRevision(page.getTenantId(), KIND, id, revision)
        .orElseThrow(() -> new IllegalArgumentException("页面版本不存在"));
    PageContent selected = readContent(saved);
    boolean live = page.isPublished();
    validate(selected, page, live);
    selected.apply(page);
    if (live) publish(page, selected, actor, commandId);
    else saveDraftRevision(page, selected, actor, commandId);
    audit.record(actor, "CONFIG_ROLLBACK", target(page), "sourceRevision=" + revision);
    return page;
  }

  @Transactional
  public PageDefinition toggle(long id, boolean enabled, String actor) {
    PageDefinition page = lock(id);
    if (enabled && !page.isEnabled()) requireRouteOwner(page, activeRoute(page));
    page.setEnabled(enabled);
    pages.saveAndFlush(page);
    audit.record(actor, "CONFIG_ENABLE", target(page), "enabled=" + enabled);
    return page;
  }

  @Transactional
  public void delete(long id, String actor) {
    PageDefinition page = lock(id);
    if (page.isPublished()) throw new IllegalArgumentException("已发布页面不能删除");
    pages.delete(page);
    audit.record(actor, "CONFIG_DELETE", target(page), "");
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public PublishedPage published(String route) {
    long tenant = TenantContext.require();
    var publication = publications.findByTenantIdAndRoute(tenant, route);
    if (publication.isPresent()) {
      PagePublication pointer = publication.get();
      PageDefinition page = pages.findByTenantIdAndId(tenant, pointer.getPageId())
          .filter(candidate -> candidate.isEnabled() && candidate.isPublished())
          .orElseThrow(PageReleaseService::notPublished);
      if (!Objects.equals(page.getActiveRevision(), pointer.getRevision())) throw new IllegalStateException("已发布页面版本不可用");
      ConfigRevision revision = revisions.findByTenantIdAndResourceKindAndResourceIdAndRevision(tenant, KIND, page.getId(), pointer.getRevision())
          .orElseThrow(() -> new IllegalStateException("已发布页面版本不可用"));
      PageContent content = readContent(revision);
      if (!Objects.equals(content.route(), pointer.getRoute())) throw new IllegalStateException("已发布页面路由不可用");
      return view(page, content);
    }
    PageDefinition legacy = pages.findByTenantIdAndRouteAndEnabledTrueAndPublishedTrueOrderByIdAsc(tenant, route).stream()
        .filter(page -> page.getActiveRevision() == null).findFirst().orElseThrow(PageReleaseService::notPublished);
    return view(legacy, PageContent.of(legacy));
  }

  @Transactional(readOnly = true)
  public long draftVersion(long id) {
    return pages.findByTenantIdAndId(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("页面不存在")).getVersion();
  }

  private PublishedPage view(PageDefinition page, PageContent content) {
    schema.validateSnapshot(content.snapshot(page.getTenantId()));
    return new PublishedPage(page.getId(), content.pageKey(), content.moduleKey(), content.name(), content.route(),
        content.configJson(), page.isEnabled(), true, page.getActiveRevision());
  }

  private void preserveLegacyPublication(PageDefinition page, String actor) {
    if (page.isPublished() && page.getActiveRevision() == null) publish(page, PageContent.of(page), actor, null);
  }

  private void publish(PageDefinition page, PageContent content, String actor, Long commandId) {
    requireRouteOwner(page, content.route());
    long revision = appendRevision(page, content, "PUBLISHED", actor, commandId);
    try {
      publications.saveAndFlush(new PagePublication(page.getId(), page.getTenantId(), content.route(), revision));
    } catch (DataIntegrityViolationException collision) {
      throw routeConflict();
    }
    page.setActiveRevision(revision);
    page.setDraftRevision(revision);
    page.setPublished(true);
    pages.saveAndFlush(page);
  }

  private void saveDraftRevision(PageDefinition page, PageContent draft, String actor, Long commandId) {
    page.setDraftRevision(appendRevision(page, draft, "DRAFT", actor, commandId));
    pages.saveAndFlush(page);
  }

  private String activeRoute(PageDefinition page) {
    if (page.getActiveRevision() == null) return page.isPublished() ? page.getRoute() : null;
    return publications.findById(page.getId()).filter(pointer -> pointer.getTenantId() == page.getTenantId())
        .orElseThrow(() -> new IllegalStateException("已发布页面路由不可用")).getRoute();
  }

  private void requireRouteOwner(PageDefinition page, String route) {
    if (route == null) return;
    long tenant = page.getTenantId();
    if (publications.findByTenantIdAndRoute(tenant, route).filter(pointer -> !pointer.getPageId().equals(page.getId())).isPresent()
        || pages.findByTenantIdAndRouteAndEnabledTrueAndPublishedTrueOrderByIdAsc(tenant, route).stream()
            .anyMatch(other -> other.getActiveRevision() == null && !other.getId().equals(page.getId())))
      throw routeConflict();
  }

  private PageDefinition lock(long id) {
    return pages.lock(TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("页面不存在"));
  }

  private void validate(PageContent content, PageDefinition page, boolean publish) {
    if (content.pageKey() == null || content.pageKey().isBlank() || content.pageKey().length() > 150
        || content.moduleKey() == null || content.moduleKey().isBlank() || content.moduleKey().length() > 100
        || content.name() == null || content.name().isBlank() || content.name().length() > 150)
      throw new IllegalArgumentException("页面标识、模块或名称无效");
    String route = content.route();
    if (route == null || route.length() > 500 || !route.startsWith("/") || route.startsWith("//")
        || route.contains("..") || route.contains("\\") || route.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("页面路由需要安全的绝对路径");
    PageDefinition snapshot = content.snapshot(page.getTenantId());
    if (publish) schema.validateForPublish(snapshot);
    else schema.parseAndValidate(snapshot);
  }

  private long appendRevision(PageDefinition page, PageContent content, String stage, String actor, Long commandId) {
    ConfigRevision revision = new ConfigRevision();
    revision.setTenantId(page.getTenantId());
    revision.setResourceKind(KIND);
    revision.setResourceId(page.getId());
    long latest = revisions.findFirstByTenantIdAndResourceKindAndResourceIdOrderByRevisionDesc(page.getTenantId(), KIND, page.getId())
        .map(ConfigRevision::getRevision).orElse(0L);
    revision.setRevision(latest + 1);
    try { revision.setSnapshotJson(mapper.writeValueAsString(content)); }
    catch (JsonProcessingException failure) { throw new IllegalStateException("页面快照无法保存", failure); }
    revision.setContentHash(hash(revision.getSnapshotJson()));
    revision.setStage(stage);
    revision.setCreatedBy(actor);
    revision.setPageReleaseCommandId(commandId);
    if ("PUBLISHED".equals(stage)) {
      revision.setPublishedAt(Instant.now());
      revision.setPublishedBy(actor);
    }
    return revisions.saveAndFlush(revision).getRevision();
  }

  PageContent readContent(ConfigRevision revision) {
    String snapshot = revision.getSnapshotJson();
    if (snapshot == null || !hash(snapshot).equals(revision.getContentHash())) throw new IllegalStateException("页面版本校验失败");
    try {
      JsonNode root = mapper.readTree(snapshot);
      if (root == null || !root.isObject()) throw new IllegalStateException("页面版本不可用");
      return new PageContent(root.path("pageKey").textValue(), root.path("moduleKey").textValue(),
          root.path("name").textValue(), root.path("route").textValue(), root.path("configJson").textValue());
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("页面版本不可用");
    }
  }

  private static String text(Map<String, Object> input, String key, String previous) {
    if (!input.containsKey(key)) return previous;
    if (input.get(key) instanceof String text) return text;
    throw new IllegalArgumentException("页面属性无效: " + key);
  }

  private static long exactVersion(Object value) {
    if (value instanceof Integer number && number >= 0) return number;
    if (value instanceof Long number && number >= 0) return number;
    throw new IllegalArgumentException("页面草稿版本无效");
  }

  private static void requireVersion(PageDefinition page, Long expectedVersion) {
    if (expectedVersion != null && expectedVersion != page.getVersion())
      throw new OperationConflictException("页面草稿已变更，请重新读取");
  }
  private static OperationConflictException routeConflict() {
    return new OperationConflictException("当前租户的已发布页面已使用此路由");
  }
  private static IllegalArgumentException notPublished() { return new IllegalArgumentException("已发布页面不存在"); }
  private static String target(PageDefinition page) { return KIND + ":" + page.getId(); }

  private static String hash(String text) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
    catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }

  record PageContent(String pageKey, String moduleKey, String name, String route, String configJson) {
    static PageContent of(PageDefinition page) {
      return new PageContent(page.getPageKey(), page.getModuleKey(), page.getName(), page.getRoute(), page.getConfigJson());
    }

    void apply(PageDefinition page) {
      page.setPageKey(pageKey);
      page.setModuleKey(moduleKey);
      page.setName(name);
      page.setRoute(route);
      page.setConfigJson(configJson);
    }

    PageDefinition snapshot(long tenantId) {
      PageDefinition snapshot = new PageDefinition();
      snapshot.setTenantId(tenantId);
      apply(snapshot);
      return snapshot;
    }
  }

  public record PublishedPage(long id, String pageKey, String moduleKey, String name, String route,
      String configJson, boolean enabled, boolean published, Long revision) {}
}
