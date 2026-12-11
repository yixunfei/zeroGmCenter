package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.repo.PageDefinitionRepository;
import com.gmweb.service.PageReleaseService.PageContent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

/** Reads current placements from the same draft and revision content used by page releases. */
@Service
public class PageAssetImpact {
  private static final int MAX_PAGES_SCANNED = 100;
  private static final int MAX_RESULTS = 20;
  private final PageDefinitionRepository pages;
  private final PageReleaseService releases;
  private final ObjectMapper mapper;

  public PageAssetImpact(PageDefinitionRepository pages, PageReleaseService releases, ObjectMapper mapper) {
    this.pages = pages;
    this.releases = releases;
    this.mapper = mapper;
  }

  Result read(long tenantId, long assetId, long after) {
    var candidates = pages.assetCandidates(tenantId, after, PageRequest.of(0, MAX_PAGES_SCANNED + 1));
    var items = new ArrayList<Usage>();
    long cursor = after;
    int consumed = 0;
    for (var candidate : candidates) {
      if (consumed == MAX_PAGES_SCANNED || items.size() == MAX_RESULTS) break;
      var page = candidate.getDraft();
      cursor = page.getId();
      consumed++;
      var draft = placement(PageContent.of(page), assetId);
      Placement published = null;
      if (page.isPublished()) {
        if (page.getActiveRevision() == null) published = draft;
        else {
          var revision = candidate.getPublished();
          if (revision == null) throw new IllegalStateException("已发布页面版本不可用");
          published = placement(releases.readContent(revision), assetId);
        }
      }
      if (draft != null || published != null) items.add(new Usage(page.getId(), page.isEnabled(), draft, published));
    }
    return new Result(items, consumed < candidates.size() ? cursor : null);
  }

  private Placement placement(PageContent page, long assetId) {
    if (page.configJson() == null) return null;
    final JsonNode root;
    try { root = mapper.readTree(page.configJson()); }
    catch (JsonProcessingException invalidLegacyPage) { return null; }
    if (root == null || !root.isObject()) return null;
    Map<Long, Integer> counts = new TreeMap<>();
    countReference(root, assetId, counts);
    countComponents(root.path("components"), assetId, counts, 1);
    if (counts.isEmpty()) return null;
    return new Placement(page.name(), page.route(), counts.entrySet().stream()
        .map(entry -> new Reference(entry.getKey(), entry.getValue())).toList());
  }

  private void countComponents(JsonNode components, long assetId, Map<Long, Integer> counts, int depth) {
    if (!components.isArray() || depth > PageSchemaValidator.MAX_DEPTH) return;
    for (JsonNode component : components) {
      countReference(component, assetId, counts);
      if ("container".equals(component.path("type").asText()))
        countComponents(component.path("children"), assetId, counts, depth + 1);
    }
  }

  private void countReference(JsonNode node, long assetId, Map<Long, Integer> counts) {
    JsonNode reference = node.path("sourceAsset");
    JsonNode id = reference.path("id");
    JsonNode revision = reference.path("revision");
    if (id.isIntegralNumber() && id.canConvertToLong() && id.longValue() == assetId
        && revision.isIntegralNumber() && revision.canConvertToLong() && revision.longValue() > 0)
      counts.merge(revision.longValue(), 1, Integer::sum);
  }

  public record Result(List<Usage> items, Long nextAfterPageId) {}
  public record Usage(long pageId, boolean enabled, Placement draft, Placement published) {}
  public record Placement(String name, String route, List<Reference> references) {}
  public record Reference(long revision, int count) {}
}
