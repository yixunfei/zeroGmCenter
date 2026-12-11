package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.QueryDefinition;
import com.gmweb.model.SavedView;
import com.gmweb.platform.CacheStore;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.repo.SavedViewRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Tuple;
import jakarta.persistence.criteria.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Declarative query engine (roadmap 4.3 / QUERY-001).
 *
 * <p>A query definition declares the source, selectable fields, filters, sorting,
 * aggregation, relations and visibility conditions. Every request is compiled into a
 * Criteria query against the whitelisted source registry, so operators can add queries
 * without touching Java code while arbitrary SQL remains impossible.
 *
 * <p>Every query is forced through tenant scoping, a bounded row limit, a mandatory time
 * range for time-series sources, a timeout and per-tenant concurrency limiting.
 */
@Service
public class QueryEngineService {
  private final QueryDefinitionRepository definitions;
  private final SavedViewRepository savedViews;
  private final QuerySourceRegistry sources;
  private final FieldPolicyService fieldPolicies;
  private final AuthorizationService authorization;
  private final CacheStore cache;
  private final MetricsService metrics;
  private final ObjectMapper mapper;
  private final int maxRows;
  private final long cacheTtlSeconds;
  private final long queryTimeoutSeconds;
  private final int approvalThreshold;
  private final DataSourceQueryService dataSourceQueries;

  @PersistenceContext
  private EntityManager entityManager;

  @Autowired
  public QueryEngineService(QueryDefinitionRepository definitions, SavedViewRepository savedViews, QuerySourceRegistry sources, FieldPolicyService fieldPolicies, AuthorizationService authorization, CacheStore cache, MetricsService metrics, ObjectMapper mapper, @Value("${app.platform.query.max-rows:1000}") int maxRows, @Value("${app.platform.query.cache-ttl-seconds:30}") long cacheTtlSeconds, @Value("${app.platform.query.timeout-seconds:10}") long queryTimeoutSeconds, @Value("${app.platform.query.approval-threshold-rows:5000}") int approvalThreshold, DataSourceQueryService dataSourceQueries) {
    this.definitions = definitions;
    this.savedViews = savedViews;
    this.sources = sources;
    this.fieldPolicies = fieldPolicies;
    this.authorization = authorization;
    this.cache = cache;
    this.metrics = metrics;
    this.mapper = mapper;
    this.maxRows = maxRows;
    this.cacheTtlSeconds = cacheTtlSeconds;
    this.queryTimeoutSeconds = queryTimeoutSeconds;
    this.approvalThreshold = approvalThreshold;
    this.dataSourceQueries = dataSourceQueries;
  }

  public QueryEngineService(QueryDefinitionRepository definitions, SavedViewRepository savedViews, QuerySourceRegistry sources, FieldPolicyService fieldPolicies, AuthorizationService authorization, CacheStore cache, MetricsService metrics, ObjectMapper mapper, int maxRows, long cacheTtlSeconds, long queryTimeoutSeconds, int approvalThreshold) { this(definitions,savedViews,sources,fieldPolicies,authorization,cache,metrics,mapper,maxRows,cacheTtlSeconds,queryTimeoutSeconds,approvalThreshold,null); }

  public record QueryPage(List<String> columns, List<Map<String, Object>> rows, long total, int page, int pageSize,
      List<Map<String, Object>> aggregates, boolean cached) {}


  private long tenant() {
    return TenantContext.require();
  }

  // ------------------------------------------------------------------- definitions

  public List<QueryDefinition> definitions() {
    return definitions.findByTenantIdOrderByQueryKeyAsc(tenant());
  }

  /** Metadata used by the visual query builder; raw entity names and SQL are never exposed. */
  public List<Map<String, Object>> catalog() {
    return sources.keys().stream().sorted().map(key -> {
      QuerySourceRegistry.Source source = sources.require(key);
      List<Map<String, Object>> fields = source.fields().stream().map(field -> {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", field.name());
        item.put("type", field.type());
        item.put("filterable", field.filterable());
        item.put("sortable", field.sortable());
        item.put("exportable", field.exportable());
        item.put("aggregatable", field.aggregatable());
        return item;
      }).toList();
      return Map.of("key", source.key(), "label", source.key(), "fields", fields,
          "operators", List.of("EQ", "NE", "GT", "GTE", "LT", "LTE", "LIKE", "IN", "IS_NULL", "NOT_NULL"));
    }).toList();
  }

  public QueryDefinition definition(String key) {
    return findDefinition(key).orElseThrow(() -> new IllegalArgumentException("Query definition not found"));
  }

  /**
   * Result-typed form of {@link #definition(String)} for the legacy download review.
   *
   * <p>Empty means the one lookup found nothing, which the review answers as a rejection instead of
   * a missing-argument failure. An own-tenant row still shadows the platform fallback, so a draft
   * own-tenant row is present here and is rejected by the caller's published check. A row that
   * cannot even be copied into {@link ResolvedDefinition} is a persisted-value violation and stays
   * an error, not an empty result.
   */
  public Optional<ResolvedDefinition> resolveForExportIfPresent(String key) {
    return findDefinition(key).map(ResolvedDefinition::of);
  }

  private Optional<QueryDefinition> findDefinition(String key) {
    Optional<QueryDefinition> own = definitions.findByTenantIdAndQueryKey(tenant(), key);
    if (own.isPresent()) return own;
    // A tenant that has not published its own definition for this key reuses the platform-wide
    // published one; the data read stays scoped to the caller's tenant.
    return definitions.findByQueryKey(key).stream()
        .filter(candidate -> Long.valueOf(1L).equals(candidate.getTenantId()))
        .filter(candidate -> "JPA".equalsIgnoreCase(candidate.getSourceKind()))
        .filter(candidate -> "PUBLISHED".equalsIgnoreCase(candidate.getStatus()))
        .findFirst();
  }

  /**
   * Resolves and copies the definition once for an export run.
   *
   * <p>Keeps the existing lookup semantics (own tenant first, then the platform tenant's published
   * JPA definition). Every later step of the run must consume this value; a change made after this
   * call only affects the next resolution.
   */
  public ResolvedDefinition resolveForExport(String key) {
    return ResolvedDefinition.of(definition(key));
  }

  /**
   * Resolves a definition for background work that has already authenticated the tenant itself
   * (export worker, schedulers) and runs without a request-scoped {@link TenantContext}.
   */
  public QueryDefinition definitionForTenant(long tenantId, String key) {
    return definitions.findByTenantIdAndQueryKey(tenantId, key)
        .orElseThrow(() -> new IllegalArgumentException("Query definition not found"));
  }

  @Transactional
  public QueryDefinition saveDefinition(Map<String, Object> body, String actor) {
    String key = Objects.toString(body.get("queryKey"), null);
    if (key == null || !key.matches("[a-z0-9][a-z0-9._-]{0,159}"))
      throw new IllegalArgumentException("queryKey is invalid");
    Map<String, Object> spec = asMap(body.get("definition"));
    if (Boolean.TRUE.equals(spec.get("visual"))) validateVisualDefinition(spec, Objects.toString(body.get("source"), null));
    QueryDefinition definition = definitions.findByTenantIdAndQueryKey(tenant(), key).orElseGet(QueryDefinition::new);
    definition.setTenantId(tenant());
    definition.setQueryKey(key);
    definition.setName(Objects.toString(body.getOrDefault("name", key), key));
    definition.setSourceKind(Objects.toString(body.getOrDefault("sourceKind", "JPA"), "JPA").toUpperCase(Locale.ROOT));
    definition.setSourceRef(Objects.toString(body.get("source"), null));
    definition.setDefinitionJson(write(spec));
    definition.setStatus(Objects.toString(body.getOrDefault("status", "DRAFT"), "DRAFT").toUpperCase(Locale.ROOT));
    if (!definition.getStatus().equals("PUBLISHED")) definition.setStatus("DRAFT");
    definition.setCreatedBy(actor);
    definition.setUpdatedAt(Instant.now());
    return definitions.save(definition);
  }

  @Transactional
  public QueryDefinition publishDefinition(long id, String actor) {
    QueryDefinition definition = definitions.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Query definition not found"));
    if ("SQL_READONLY".equalsIgnoreCase(definition.getSourceKind()) || "HTTP_JSON".equalsIgnoreCase(definition.getSourceKind())) dataSourceQueries.validate(definition);
    else compile(definition.getSourceRef(), read(definition.getDefinitionJson()), tenant(), 0, 1, true);
    definition.setStatus("PUBLISHED");
    definition.setUpdatedAt(Instant.now());
    return definitions.save(definition);
  }

  /** Validates and explains a definition without returning data. */
  public Map<String, Object> explain(String queryKey) {
    QueryDefinition definition = definition(queryKey);
    Map<String, Object> spec = read(definition.getDefinitionJson());
    QuerySourceRegistry.Source source = sources.require(definition.getSourceRef());
    List<String> selected = selectFields(spec, source);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("queryKey", queryKey);
    result.put("source", source.key());
    result.put("availableFields", source.fields().stream().map(QuerySourceRegistry.FieldSpec::name).toList());
    result.put("selectedFields", selected);
    result.put("filterableFields", source.fields().stream().filter(QuerySourceRegistry.FieldSpec::filterable)
        .map(QuerySourceRegistry.FieldSpec::name).toList());
    result.put("aggregations", spec.get("aggregations"));
    result.put("tenantScoped", true);
    result.put("maxRows", maxRows);
    result.put("forcedTimeRangeHours", spec.get("maxTimeRangeHours"));
    return result;
  }

  public void requirePublished(String key){ assertPublished(resolveForExport(key)); }

  /** Published check on a captured value; the single predicate for both generation and lookup. */
  public void assertPublished(ResolvedDefinition definition) {
    if (!"PUBLISHED".equalsIgnoreCase(definition.status()))
      throw new IllegalStateException("Query definition is not published");
  }

  /** Checks that the caller may read this query's source fields (interactive entry points). */
  public void assertReadable(QueryDefinition definition) {
    ResolvedDefinition resolved = ResolvedDefinition.of(definition);
    assertDefinitionScope(
        resolved,
        new LegacyArtifactScope(
            TenantContext.gameId(), TenantContext.environmentId(), TenantContext.zoneId()));
    assertFieldsViewable(resolved);
  }

  /** Scope predicate with an explicit scope; generation passes the job's persisted scope. */
  public void assertDefinitionScope(ResolvedDefinition definition, LegacyArtifactScope scope) {
    if (!definition.scopeAllowlist().permits(scope))
      throw new org.springframework.security.access.AccessDeniedException(
          "Query is not available in the current scope");
  }

  /** Field VIEW check on the captured definition, independent of any scope context. */
  public void assertFieldsViewable(ResolvedDefinition definition) {
    for (String field : selectedFields(definition)) {
      FieldPolicyService.Decision decision =
          fieldPolicies.decide(definition.sourceRef(), field, FieldPolicyService.Action.VIEW);
      if (!decision.allowed())
        throw new org.springframework.security.access.AccessDeniedException(
            "Field is not readable: " + field);
    }
  }
  public boolean requiresExportApproval(QueryDefinition definition) {
    return definition.getExportApprovalThreshold() > 0 || approvalThreshold > 0;
  }

  // ----------------------------------------------------------------------- running

  /** Runs a query for the current request scope, applying the caller's field permissions. */
  public QueryPage run(String queryKey, Map<String, Object> request) {
    QueryDefinition definition = definition(queryKey);
    // A draft is only executable by its author role; every other caller must see a published definition.
    if (!"PUBLISHED".equalsIgnoreCase(definition.getStatus())
        && !authorization.has(SecurityContextHolder.getContext().getAuthentication(), "query:manage")) {
      throw new IllegalStateException("Query definition is not published");
    }
    return executeRun(definition, request);
  }

  /** Runs a published query only. Used by end-user and federated entry points. */
  public QueryPage runPublished(String queryKey, Map<String, Object> request) {
    QueryDefinition definition = definition(queryKey);
    if (!"PUBLISHED".equalsIgnoreCase(definition.getStatus())) {
      throw new IllegalStateException("Query definition is not published");
    }
    return executeRun(definition, request);
  }

  private QueryPage executeRun(QueryDefinition definition, Map<String, Object> request) {
    String queryKey = definition.getQueryKey();
    if ("SQL_READONLY".equalsIgnoreCase(definition.getSourceKind()) || "HTTP_JSON".equalsIgnoreCase(definition.getSourceKind())) { if (dataSourceQueries == null) throw new IllegalStateException("Data source query connector is unavailable"); dataSourceQueries.validate(definition); }
    assertReadable(definition);
    long started = System.nanoTime();
    boolean cacheable = Boolean.TRUE.equals(request.get("cache")) || definition.getId() != null
        && Boolean.TRUE.equals(read(definition.getDefinitionJson()).get("cacheable"));
    String cacheKey = cacheKey(definition, request);
    if (cacheable && !Boolean.TRUE.equals(request.get("refresh"))) {
      Optional<String> hit = cache.get(cacheKey);
      if (hit.isPresent()) {
        metrics.recordQuery(true, Duration.ofNanos(System.nanoTime() - started));
        return decorate(readPage(hit.get()), true);
      }
    }
    QueryPage page = executeDefinition(definition, request);
    if (cacheable && cacheTtlSeconds > 0) {
      cache.put(cacheKey, writePage(page), Duration.ofSeconds(cacheTtlSeconds));
    } else if (!cacheable && definition.getId() != null) {
      // Authoring previews must reflect the definition that was just edited, so any page an
      // earlier cacheable run stored under the same parameters is dropped.
      cache.evict(cacheKey);
    }
    metrics.recordQuery(false, Duration.ofNanos(System.nanoTime() - started));
    return page;
  }

  /**
   * Executes one captured definition for the export worker, without interactive field filtering.
   *
   * <p>Every check and the dispatch read the passed value only; the repository is never consulted.
   * The receipt carries the same value so callers cannot attribute the result to a later edit.
   */
  public ResolvedQueryPage runResolved(
      ResolvedDefinition definition,
      long executionTenantId,
      LegacyArtifactScope scope,
      Map<String, Object> request) {
    if (executionTenantId != tenant())
      throw new IllegalArgumentException("Export tenant does not match context");
    assertPublished(definition);
    assertDefinitionScope(definition, scope);
    QueryPage page =
        switch (definition.sourceKind()) {
          case JPA -> execute(definition, request, executionTenantId, false);
          case SQL_READONLY, HTTP_JSON ->
              dataSourceQueries.run(ExternalQueryInput.of(definition), request);
        };
    return new ResolvedQueryPage(definition, page);
  }

  private QueryPage executeDefinition(QueryDefinition definition, Map<String, Object> request) {
    if (external(definition)) {
      QueryPage page = dataSourceQueries.run(definition, request);
      List<Map<String, Object>> rows = page.rows().stream()
          .map(row -> fieldPolicies.maskRow(definition.getSourceRef(), row)).toList();
      return new QueryPage(page.columns(), rows, page.total(), page.page(), page.pageSize(), page.aggregates(), false);
    }
    return execute(definition, request, tenant(), true);
  }

  private QueryPage execute(QueryDefinition definition, Map<String, Object> request, long tenantId,
      boolean applyFieldPolicies) {
    return execute(ResolvedDefinition.of(definition), request, tenantId, applyFieldPolicies);
  }

  private QueryPage execute(ResolvedDefinition definition, Map<String, Object> request, long tenantId,
      boolean applyFieldPolicies) {
    Map<String, Object> spec = read(definition.definitionJson());
    String sourceRef = definition.sourceRef();
    int page = boundedInt(request.get("page"), 0, 0, 100000, "page");
    int pageSize = boundedInt(request.get("pageSize"), 20, 1, maxRows, "pageSize");
    List<String> columns = selectFields(spec, sources.require(sourceRef));
    if (applyFieldPolicies) {
      columns = columns.stream()
          .filter(field -> fieldPolicies.decide(sourceRef, field, FieldPolicyService.Action.VIEW).allowed())
          .toList();
      if (columns.isEmpty())
        throw new org.springframework.security.access.AccessDeniedException("No field of this query is readable");
    }
    List<Map<String, Object>> aggregateRows = new ArrayList<>();
    long total;
    List<Map<String, Object>> rows;
    List<String> effectiveColumns = columns;
    try {
      total = countRows(sourceRef, spec, request, tenantId);
      rows = fetchRows(sourceRef, spec, request, tenantId, effectiveColumns, page, pageSize);
      for (Map<String, Object> aggregation : aggregations(spec)) {
        aggregateRows.add(aggregate(sourceRef, spec, request, tenantId, aggregation));
      }
    } catch (IllegalArgumentException | org.springframework.security.access.AccessDeniedException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("Query could not be executed: " + e.getClass().getSimpleName());
    }
    if (applyFieldPolicies) {
      List<Map<String, Object>> masked = new ArrayList<>(rows.size());
      for (Map<String, Object> row : rows) masked.add(maskRow(sourceRef, row));
      rows = masked;
    }
    return new QueryPage(effectiveColumns, rows, total, page, pageSize, aggregateRows, false);
  }

  private Map<String, Object> maskRow(String resourceKind, Map<String, Object> row) {
    Map<String, Object> masked = new LinkedHashMap<>();
    for (Map.Entry<String, Object> entry : row.entrySet()) {
      FieldPolicyService.Decision decision = fieldPolicies.decide(resourceKind, entry.getKey(),
          FieldPolicyService.Action.VIEW);
      Object value = entry.getValue();
      if (decision.masked() && value != null) value = fieldPolicies.mask(String.valueOf(value), decision.maskPattern());
      masked.put(entry.getKey(), value);
    }
    return masked;
  }

  private long countRows(String sourceRef, Map<String, Object> spec, Map<String, Object> request, long tenantId) {
    QuerySourceRegistry.Source source = sources.require(sourceRef);
    CriteriaBuilder builder = entityManager.getCriteriaBuilder();
    CriteriaQuery<Long> query = builder.createQuery(Long.class);
    Root<?> root = query.from(source.entity());
    query.select(builder.count(root));
    query.where(predicates(builder, root, source, spec, request, tenantId).toArray(new Predicate[0]));
    Long value = entityManager.createQuery(query).getSingleResult();
    return value == null ? 0 : value;
  }

  private List<Map<String, Object>> fetchRows(String sourceRef, Map<String, Object> spec,
      Map<String, Object> request, long tenantId, List<String> columns, int page, int pageSize) {
    QuerySourceRegistry.Source source = sources.require(sourceRef);
    CriteriaBuilder builder = entityManager.getCriteriaBuilder();
    CriteriaQuery<Tuple> query = builder.createTupleQuery();
    Root<?> root = query.from(source.entity());
    List<Selection<?>> selections = new ArrayList<>();
    for (String column : columns) {
      QuerySourceRegistry.FieldSpec field = field(source, column);
      selections.add(root.get(field.attribute()).alias(column));
    }
    query.multiselect(selections);
    query.where(predicates(builder, root, source, spec, request, tenantId).toArray(new Predicate[0]));
    List<String> sortFields = sortFields(spec, request, source);
    List<Order> orders = new ArrayList<>();
    for (String sort : sortFields) {
      boolean descending = sort.startsWith("-");
      String name = descending ? sort.substring(1) : sort;
      QuerySourceRegistry.FieldSpec field = field(source, name);
      if (!field.sortable()) throw new IllegalArgumentException("Field is not sortable: " + name);
      orders.add(descending ? builder.desc(root.get(field.attribute())) : builder.asc(root.get(field.attribute())));
    }
    if (orders.isEmpty()) {
      QuerySourceRegistry.FieldSpec idField = field(source, "id");
      orders.add(builder.asc(root.get(idField.attribute())));
    }
    query.orderBy(orders);
    var typed = entityManager.createQuery(query);
    typed.setMaxResults(pageSize);
    typed.setFirstResult(page * pageSize);
    try {
      typed.unwrap(org.hibernate.query.Query.class).setTimeout(Math.toIntExact(queryTimeoutSeconds));
    } catch (RuntimeException ignored) {
      // A non-Hibernate provider cannot express the JDBC query timeout; the datasource
      // timeout still applies.
    }
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Tuple tuple : typed.getResultList()) {
      Map<String, Object> row = new LinkedHashMap<>();
      for (String column : columns) row.put(column, normalize(tuple.get(column)));
      rows.add(row);
    }
    return rows;
  }

  private Map<String, Object> aggregate(String sourceRef, Map<String, Object> spec, Map<String, Object> request,
      long tenantId, Map<String, Object> aggregation) {
    String function = Objects.toString(aggregation.get("function"), "COUNT").toUpperCase(Locale.ROOT);
    if (!Set.of("COUNT", "SUM", "AVG", "MIN", "MAX").contains(function))
      throw new IllegalArgumentException("Unsupported aggregation function");
    QuerySourceRegistry.Source source = sources.require(sourceRef);
    CriteriaBuilder builder = entityManager.getCriteriaBuilder();
    CriteriaQuery<Tuple> query = builder.createTupleQuery();
    Root<?> root = query.from(source.entity());
    String alias = Objects.toString(aggregation.getOrDefault("alias", function.toLowerCase(Locale.ROOT)), "value");
    String fieldName = Objects.toString(aggregation.get("field"), "id");
    QuerySourceRegistry.FieldSpec field = field(source, fieldName);
    if ("COUNT".equals(function) && "*".equals(fieldName)) {
      query.multiselect(builder.count(root).alias(alias));
    } else {
      if (!field.aggregatable()) throw new IllegalArgumentException("Field cannot be aggregated: " + fieldName);
      Expression<?> rawExpression = root.get(field.attribute());
      Expression<? extends Number> expression = switch (field.type()) {
        case "INT" -> rawExpression.as(Integer.class);
        case "LONG" -> rawExpression.as(Long.class);
        case "DECIMAL" -> rawExpression.as(java.math.BigDecimal.class);
        default -> throw new IllegalArgumentException("Field cannot be aggregated: " + fieldName);
      };
      Expression<?> selection = switch (function) {
        case "COUNT" -> builder.count(expression);
        case "SUM" -> builder.sum(expression);
        case "AVG" -> builder.avg(expression);
        case "MIN" -> builder.min(expression);
        default -> builder.max(expression);
      };
      query.multiselect(selection.alias(alias));
    }
    query.where(predicates(builder, root, source, spec, request, tenantId).toArray(new Predicate[0]));
    Tuple tuple = entityManager.createQuery(query).getSingleResult();
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("alias", alias);
    result.put("function", function);
    result.put("field", fieldName);
    result.put("value", normalize(tuple.get(alias)));
    return result;
  }

  private List<Predicate> predicates(CriteriaBuilder builder, Root<?> root, QuerySourceRegistry.Source source,
      Map<String, Object> spec, Map<String, Object> request, long tenantId) {
    List<Predicate> predicates = new ArrayList<>();
    // Tenant isolation is unconditional and cannot be overridden by a request.
    predicates.add(builder.equal(root.get(source.tenantAttribute()), tenantId));
    for (Map<String, Object> filter : filters(spec, request)) {
      String fieldName = Objects.toString(filter.get("field"), null);
      if (fieldName == null) throw new IllegalArgumentException("Filter is missing a field");
      if (!source.fields().stream().anyMatch(candidate -> candidate.name().equals(fieldName)))
        throw new IllegalArgumentException("Unknown filter field: " + fieldName);
      QuerySourceRegistry.FieldSpec field = field(source, fieldName);
      if (!field.filterable()) throw new IllegalArgumentException("Field is not filterable: " + fieldName);
      String operator = Objects.toString(filter.getOrDefault("operator", "EQ"), "EQ").toUpperCase(Locale.ROOT);
      Object value = filter.get("value");
      Path<?> path = root.get(field.attribute());
      Expression<?> typed = convert(builder, path, field, value);
      predicates.add(switch (operator) {
        case "EQ" -> builder.equal(path, typed);
        case "NE" -> builder.notEqual(path, typed);
        case "GT" -> builder.greaterThan((Expression<? extends Comparable>) path, (Comparable) typed);
        case "GTE" -> builder.greaterThanOrEqualTo((Expression<? extends Comparable>) path, (Comparable) typed);
        case "LT" -> builder.lessThan((Expression<? extends Comparable>) path, (Comparable) typed);
        case "LTE" -> builder.lessThanOrEqualTo((Expression<? extends Comparable>) path, (Comparable) typed);
        case "LIKE" -> builder.like(builder.lower(path.as(String.class)), "%" + String.valueOf(value).toLowerCase(Locale.ROOT) + "%");
        case "IN" -> path.in(convertList(builder, field, value));
        case "IS_NULL" -> builder.isNull(path);
        case "NOT_NULL" -> builder.isNotNull(path);
        default -> throw new IllegalArgumentException("Unsupported filter operator");
      });
    }
    applyTimeRange(builder, root, source, spec, request, predicates);
    return predicates;
  }

  /** Time-series sources must always be queried with a bounded range (roadmap 4.3). */
  private void applyTimeRange(CriteriaBuilder builder, Root<?> root, QuerySourceRegistry.Source source,
      Map<String, Object> spec, Map<String, Object> request, List<Predicate> predicates) {
    Object maxHours = spec.get("maxTimeRangeHours");
    Instant from = parseInstant(request.get("from"));
    Instant to = parseInstant(request.get("to"));
    if (from == null) {
      from = maxHours instanceof Number number ? Instant.now().minusSeconds(number.longValue() * 3600)
          : Instant.now().minus(Duration.ofDays(7));
    }
    if (to == null) to = Instant.now();
    if (from.isAfter(to)) throw new IllegalArgumentException("Time range is inverted");
    if (maxHours instanceof Number number) {
      long allowed = number.longValue() * 3600L;
      if (Duration.between(from, to).toSeconds() > allowed)
        throw new IllegalArgumentException("Time range exceeds the allowed window of " + number + " hours");
    }
    boolean hasVisibleFilter = false;
    for (Map<String, Object> filter : filters(spec, request)) {
      String fieldName = Objects.toString(filter.get("field"), "");
      if (source.fields().stream().anyMatch(candidate -> candidate.name().equals(fieldName))) {
        String attribute = field(source, fieldName).attribute();
        if (attribute.contains("At") || attribute.contains("Time") || attribute.contains("time")) hasVisibleFilter = true;
      }
    }
    if (hasVisibleFilter) return;
    for (QuerySourceRegistry.FieldSpec candidate : source.fields()) {
      if ("INSTANT".equals(candidate.type()) && candidate.filterable()) {
        predicates.add(builder.greaterThanOrEqualTo(root.get(candidate.attribute()).as(Instant.class), from));
        predicates.add(builder.lessThanOrEqualTo(root.get(candidate.attribute()).as(Instant.class), to));
        return;
      }
    }
  }

  @SuppressWarnings("unchecked")
  private Expression<?> convert(CriteriaBuilder builder, Path<?> path, QuerySourceRegistry.FieldSpec field, Object value) {
    if (value == null) return path;
    return switch (field.type()) {
      case "LONG" -> builder.literal(Long.parseLong(String.valueOf(value)));
      case "INT" -> builder.literal(Integer.parseInt(String.valueOf(value)));
      case "INSTANT" -> builder.literal(parseInstant(value));
      case "DECIMAL" -> builder.literal(new java.math.BigDecimal(String.valueOf(value)));
      default -> builder.literal(String.valueOf(value));
    };
  }

  private List<Object> convertList(CriteriaBuilder builder, QuerySourceRegistry.FieldSpec field, Object value) {
    if (!(value instanceof Collection<?> collection)) throw new IllegalArgumentException("IN requires a list value");
    List<Object> converted = new ArrayList<>();
    for (Object item : collection) converted.add(convert(builder, null, field, item));
    return converted;
  }

  private List<Map<String, Object>> filters(Map<String, Object> spec, Map<String, Object> request) {
    List<Map<String, Object>> combined = new ArrayList<>();
    Object declared = spec.get("filters");
    if (declared instanceof List<?> list) {
      for (Object item : list) if (item instanceof Map<?, ?> map) combined.add(asMap(map));
    }
    Object requested = request.get("filters");
    if (requested instanceof List<?> list) {
      for (Object item : list) if (item instanceof Map<?, ?> map) combined.add(asMap(map));
    }
    return combined;
  }

  private List<String> sortFields(Map<String, Object> spec, Map<String, Object> request, QuerySourceRegistry.Source source) {
    Object requested = request.get("sort");
    if (requested instanceof String text && !text.isBlank()) return List.of(text.split(","));
    Object declared = spec.get("sort");
    if (declared instanceof String text && !text.isBlank()) return List.of(text.split(","));
    if (declared instanceof List<?> list) return list.stream().map(String::valueOf).toList();
    return List.of();
  }

  private List<String> selectFields(Map<String, Object> spec, QuerySourceRegistry.Source source) {
    Object declared = spec.get("fields");
    List<String> selected = new ArrayList<>();
    if (declared instanceof List<?> list) {
      for (Object item : list) {
        String name = String.valueOf(item);
        if (!source.fields().stream().anyMatch(candidate -> candidate.name().equals(name)))
          throw new IllegalArgumentException("Unknown field: " + name);
        selected.add(name);
      }
    }
    if (selected.isEmpty()) {
      for (QuerySourceRegistry.FieldSpec field : source.fields()) if (field.exportable()) selected.add(field.name());
    }
    return selected;
  }

  private List<Map<String, Object>> aggregations(Map<String, Object> spec) {
    Object declared = spec.get("aggregations");
    if (!(declared instanceof List<?> list)) return List.of();
    List<Map<String, Object>> parsed = new ArrayList<>();
    for (Object item : list) if (item instanceof Map<?, ?> map) parsed.add(asMap(map));
    return parsed;
  }

  private QuerySourceRegistry.FieldSpec field(QuerySourceRegistry.Source source, String name) {
    return source.fields().stream().filter(candidate -> candidate.name().equals(name)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Unknown field: " + name));
  }

  private Object normalize(Object value) {
    if (value instanceof Instant instant) return instant.toString();
    if (value instanceof java.time.LocalDateTime time) return time.toString();
    if (value instanceof java.math.BigDecimal decimal) return decimal.doubleValue();
    return value;
  }

  private int boundedInt(Object value, int fallback, int min, int max, String field) {
    if (value == null) return fallback;
    int parsed;
    try {
      parsed = Integer.parseInt(String.valueOf(value));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(field + " must be a number");
    }
    if (parsed < min || parsed > max) throw new IllegalArgumentException(field + " is out of range");
    return parsed;
  }

  private Instant parseInstant(Object value) {
    if (value == null || String.valueOf(value).isBlank()) return null;
    try {
      return Instant.parse(String.valueOf(value));
    } catch (Exception e) {
      try {
        return Instant.ofEpochMilli(Long.parseLong(String.valueOf(value)));
      } catch (NumberFormatException ignored) {
        throw new IllegalArgumentException("Timestamp is invalid: " + value);
      }
    }
  }

  /** Single field-set dispatch; every caller reads the captured value. */
  public List<String> selectedFields(ResolvedDefinition definition) {
    return switch (definition.sourceKind()) {
      case JPA -> selectFields(read(definition.definitionJson()), sources.require(definition.sourceRef()));
      case SQL_READONLY, HTTP_JSON ->
          dataSourceQueries.selectedFields(ExternalQueryInput.of(definition));
    };
  }

  public List<String> selectedFields(QueryDefinition definition) {
    return selectedFields(ResolvedDefinition.of(definition));
  }

  private boolean external(QueryDefinition definition) {
    return QuerySourceKind.parse(definition.getSourceKind()).external();
  }

  private String cacheKey(QueryDefinition definition, Map<String, Object> request) {
    Map<String, Object> identity = new LinkedHashMap<>();
    Map<String, Object> parameters = new TreeMap<>(request);
    parameters.remove("cache");
    parameters.remove("refresh");
    identity.put("request", parameters);
    identity.put("definition", Arrays.asList(definition.getId(), definition.getSourceKind(), definition.getSourceRef(),
        definition.getDefinitionJson(), String.valueOf(definition.getUpdatedAt())));
    identity.put("game", TenantContext.gameId());
    identity.put("environment", TenantContext.environmentId());
    identity.put("zone", TenantContext.zoneId());
    identity.put("actor", TenantContext.actor());
    identity.put("policies", selectedFields(definition).stream()
        .map(field -> fieldPolicies.decide(definition.getSourceRef(), field, FieldPolicyService.Action.VIEW)).toList());
    try {
      byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
          .digest(write(identity).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return "q:" + tenant() + ":" + definition.getQueryKey() + ":" + HexFormat.of().formatHex(digest);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  // -------------------------------------------------------------------- saved views

  public List<SavedView> views(String queryKey) {
    return savedViews.findByTenantIdAndQueryKeyOrderByViewKeyAsc(tenant(), queryKey).stream()
        .filter(view -> view.isShared() || Objects.equals(view.getOwner(), TenantContext.actor()))
        .toList();
  }

  @Transactional
  public void deleteView(long id, String actor) {
    SavedView view = savedViews.findByTenantIdAndId(tenant(), id).orElseThrow(() -> new IllegalArgumentException("Saved view not found"));
    if (!view.isShared() && !Objects.equals(view.getOwner(), actor)) throw new org.springframework.security.access.AccessDeniedException("View belongs to another user");
    savedViews.delete(view);
  }

  @Transactional
  public SavedView saveView(String queryKey, Map<String, Object> body, boolean shared, String actor) {
    definition(queryKey);
    String viewKey = Objects.toString(body.get("viewKey"), null);
    if (viewKey == null || !viewKey.matches("[a-z0-9][a-z0-9._-]{0,159}"))
      throw new IllegalArgumentException("viewKey is invalid");
    SavedView view = savedViews.findByTenantIdAndQueryKeyAndViewKey(tenant(), queryKey, viewKey)
        .orElseGet(SavedView::new);
    view.setTenantId(tenant());
    view.setQueryKey(queryKey);
    view.setViewKey(viewKey);
    view.setName(Objects.toString(body.getOrDefault("name", viewKey), viewKey));
    view.setFiltersJson(write(body.getOrDefault("filters", Map.of())));
    view.setShared(shared);
    view.setOwner(actor);
    return savedViews.save(view);
  }

  private void validateVisualDefinition(Map<String, Object> spec, String sourceRef) {
    if (sourceRef == null || sourceRef.isBlank()) throw new IllegalArgumentException("Query definition requires a source");
    QuerySourceRegistry.Source source = sources.require(sourceRef);
    Object fields = spec.get("fields");
    if (!(fields instanceof Collection<?> selected) || selected.isEmpty()) throw new IllegalArgumentException("At least one field is required");
    selectFields(spec, source);
    Object filters = spec.getOrDefault("filters", List.of());
    if (!(filters instanceof Collection<?>)) throw new IllegalArgumentException("filters must be a list");
    for (Object item : (Collection<?>) filters) {
      Map<String, Object> filter = asMap(item);
      String fieldName = Objects.toString(filter.get("field"), "");
      field(source, fieldName);
      String operator = Objects.toString(filter.getOrDefault("operator", "EQ"), "EQ").toUpperCase(Locale.ROOT);
      if (!Set.of("EQ", "NE", "GT", "GTE", "LT", "LTE", "LIKE", "IN", "IS_NULL", "NOT_NULL").contains(operator)) throw new IllegalArgumentException("Unsupported filter operator");
      if (!field(source, fieldName).filterable()) throw new IllegalArgumentException("Field is not filterable: " + fieldName);
    }
    Object sort = spec.get("sort");
    if (sort instanceof Collection<?> sorts) for (Object item : sorts) {
      String name = String.valueOf(item); String fieldName = name.startsWith("-") ? name.substring(1) : name;
      if (!field(source, fieldName).sortable()) throw new IllegalArgumentException("Field is not sortable: " + fieldName);
    }
    int pageSize = boundedInt(spec.get("pageSize"), 20, 1, maxRows, "pageSize");
    Object ttl = spec.get("cacheTtlSeconds");
    if (ttl != null) boundedInt(ttl, 0, 0, Math.toIntExact(Math.min(cacheTtlSeconds * 10, 3600)), "cacheTtlSeconds");
    spec.put("pageSize", pageSize);
  }
  private void compile(String sourceRef, Map<String, Object> spec, long tenantId, int page, int pageSize,
      boolean validateOnly) {
    if (sourceRef == null) throw new IllegalArgumentException("Query definition requires a source");
    sources.require(sourceRef);
    selectFields(spec, sources.require(sourceRef));
  }

  private String write(Object value) {
    try {
      return mapper.writeValueAsString(value == null ? Map.of() : value);
    } catch (Exception e) {
      throw new IllegalArgumentException("Query payload is not serializable");
    }
  }

  private String writePage(QueryPage page) {
    return write(Map.of("columns", page.columns(), "rows", page.rows(), "total", page.total(), "page", page.page(),
        "pageSize", page.pageSize(), "aggregates", page.aggregates()));
  }

  @SuppressWarnings("unchecked")
  private QueryPage readPage(String json) {
    try {
      Map<String, Object> value = mapper.readValue(json, Map.class);
      return new QueryPage((List<String>) value.get("columns"), (List<Map<String, Object>>) value.get("rows"),
          ((Number) value.get("total")).longValue(), ((Number) value.get("page")).intValue(),
          ((Number) value.get("pageSize")).intValue(), (List<Map<String, Object>>) value.getOrDefault("aggregates", List.of()),
          true);
    } catch (Exception e) {
      throw new IllegalStateException("Cached query page is invalid", e);
    }
  }

  private QueryPage decorate(QueryPage page, boolean cached) {
    return new QueryPage(page.columns(), page.rows(), page.total(), page.page(), page.pageSize(), page.aggregates(), cached);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> read(String json) {
    Map<String, Object> value;
    try {
      value = mapper.readValue(json == null ? "{}" : json, Map.class);
    } catch (Exception e) {
      throw new IllegalArgumentException("Query definition is invalid");
    }
    // A JSON literal null parses to Java null; every caller needs a document object.
    if (value == null) throw new IllegalArgumentException("Query definition is invalid");
    return value;
  }

  private Map<String, Object> asMap(Object value) {
    if (value instanceof Map<?, ?> map) {
      Map<String, Object> result = new LinkedHashMap<>();
      map.forEach((key, item) -> result.put(String.valueOf(key), item));
      return result;
    }
    throw new IllegalArgumentException("Expected a JSON object");
  }
}
