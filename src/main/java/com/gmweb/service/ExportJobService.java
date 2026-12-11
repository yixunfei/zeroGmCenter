package com.gmweb.service;

import com.gmweb.model.ExportJob;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.ExportJobApprovalStore;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.LegacyExportArtifactSql;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Asynchronous export to object storage with approval, watermark, expiry and audit (roadmap 4.3 and
 * 4.8 / QUERY-001, SEC-001).
 *
 * <p>Exports serialize one bounded query page outside the web request thread.
 */
@Service
public class ExportJobService {
  static final class ApprovedReceipt extends LegacyApprovalWriteReceipt {
    private ApprovedReceipt(long tenant, long child) { super(tenant, null, null, child,
        LegacyApprovalHint.Kind.APPROVAL_DECIDED, LegacyApprovalHint.Outcome.APPROVED); }
  }
  static final class RejectedReceipt extends LegacyApprovalWriteReceipt {
    private RejectedReceipt(long tenant, long child) { super(tenant, null, null, child,
        LegacyApprovalHint.Kind.APPROVAL_DECIDED, LegacyApprovalHint.Outcome.REJECTED); }
  }
  static final class RejectedTerminalReceipt extends LegacyApprovalWriteReceipt {
    private RejectedTerminalReceipt(long tenant, long child) { super(tenant, null, null, child,
        LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.REJECTED); }
  }
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalCommitHooks commitHooks;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalSourceDispatcher sourceDispatcher;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyExportFailureService failureWriter;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyExportExecutionSubjectService executionSubject;
  private final ExportJobRepository jobs;
  private final ExportJobApprovalStore approvalStore;
  private final LegacyExportApprovalExpiryService approvalExpiry;
  private final AuthorizationService authorization;
  private final QueryEngineService queries;
  private final ObjectStore objectStore;
  private final ExportQuotaService quotas;
  private final FieldPolicyService fieldPolicies;
  private final LegacyExportProjection projection;
  private final LegacyArtifactScopeCapture scopeCapture;
  private final LegacyExportArtifactFactory artifactFactory;
  private final LegacyExportArtifactCompletionService completion;
  private final LegacyExportArtifactSql artifactSql;
  private final AuditService audit;
  private final MetricsService metrics;
  private final LegacyExportDownloadReadService downloads;

  public ExportJobService(
      ExportJobRepository jobs,
      ExportJobApprovalStore approvalStore,
      LegacyExportApprovalExpiryService approvalExpiry,
      AuthorizationService authorization,
      QueryEngineService queries,
      ObjectStore objectStore,
      ExportQuotaService quotas,
      FieldPolicyService fieldPolicies,
      LegacyExportProjection projection,
      LegacyArtifactScopeCapture scopeCapture,
      LegacyExportArtifactFactory artifactFactory,
      LegacyExportArtifactCompletionService completion,
      LegacyExportArtifactSql artifactSql,
      AuditService audit,
      MetricsService metrics,
      LegacyExportDownloadReadService downloads) {
    this.jobs = jobs;
    this.approvalStore = approvalStore;
    this.approvalExpiry = approvalExpiry;
    this.authorization = authorization;
    this.queries = queries;
    this.objectStore = objectStore;
    this.quotas = quotas;
    this.fieldPolicies = fieldPolicies;
    this.projection = projection;
    this.scopeCapture = scopeCapture;
    this.artifactFactory = artifactFactory;
    this.completion = completion;
    this.artifactSql = artifactSql;
    this.audit = audit;
    this.metrics = metrics;
    this.downloads = downloads;
  }

  private long tenant() {
    return TenantContext.require();
  }

  /**
   * Requests an export. The legacy approval switch is evaluated at admission, before reading rows.
   */
  @Transactional
  public ExportJob request(
      String queryKey, Map<String, Object> query, String format, String actor) {
    QueryDefinition definition = queries.definition(queryKey);
    queries.requirePublished(queryKey);
    queries.assertReadable(definition);
    if (!definition.isExportAllowed())
      throw new IllegalArgumentException("Export is disabled for this query");
    boolean approvalRequired = queries.requiresExportApproval(definition);
    ExportJob job = new ExportJob();
    job.setTenantId(tenant());
    job.setQueryKey(queryKey);
    Map<String, Object> parameters = new LinkedHashMap<>(query == null ? Map.of() : query);
    parameters.put(
        "_exportFields",
        fieldPolicies.exportableFields(
            definition.getSourceRef(), queries.selectedFields(definition)));
    parameters.put("_gameId", TenantContext.gameId());
    parameters.put("_environmentId", TenantContext.environmentId());
    parameters.put("_zoneId", TenantContext.zoneId());
    parameters.put("_sourceRef", definition.getSourceRef());
    job.setQueryJson(write(parameters));
    job.setFormat(ExportDocument.format(format));
    job.setRequestedBy(actor);
    job.setStatus(approvalRequired ? ExportJob.PENDING_APPROVAL : ExportJob.PENDING);
    job.setApprovalState(approvalRequired ? "PENDING" : "NOT_REQUIRED");
    ExportJob saved = jobs.save(job);
    audit.record(
        actor,
        "EXPORT_REQUESTED",
        queryKey,
        "exportJobId=" + saved.getId() + ",status=" + saved.getStatus());
    return saved;
  }

  /** Anchor-based lookup used by scheduler recovery (P1 probe / cancel convergence). */
  public Optional<ExportJob> findByRequestKey(String requestKey) {
    return jobs.findByTenantIdAndRequestKey(tenant(), requestKey);
  }

  /**
   * R4 §6: scheduler-side EXPORT accept with (tenant, request_key) as the only idempotency anchor.
   * Same key + same request fingerprint reuses the row; a different fingerprint is a business
   * rejection. A concurrent same-key insert loses to the unique constraint; the caller must catch
   * DataIntegrityViolationException, then requery this anchor in a fresh transaction and reuse.
   */
  @Transactional
  public ExportJob request(
      String queryKey, Map<String, Object> query, String format, String actor, String requestKey) {
    String fingerprint = requestFingerprint(queryKey, query, format, actor);
    Optional<ExportJob> existing = jobs.findByTenantIdAndRequestKey(tenant(), requestKey);
    if (existing.isPresent()) {
      ExportJob job = existing.get();
      if (!fingerprint.equals(job.getRequestHash()))
        throw new OperationConflictException("request_key fingerprint mismatch");
      return job;
    }
    ExportJob job = request(queryKey, query, format, actor);
    job.setRequestKey(requestKey);
    job.setRequestHash(fingerprint);
    return jobs.save(job);
  }

  static String requestFingerprint(String queryKey, Map<String, Object> query, String format, String actor) {
    try {
      String canonical = canonicalRequest(queryKey, query, format, actor);
      byte[] digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(canonical.getBytes(StandardCharsets.UTF_8));
      StringBuilder sb = new StringBuilder(digest.length * 2);
      for (byte b : digest) sb.append(String.format("%02x", b));
      return sb.toString();
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /** Typed, order-stable encoding. Map.toString is ambiguous across separators and nested values. */
  static String canonicalRequest(String queryKey, Map<String, Object> query, String format, String actor) {
    StringBuilder out = new StringBuilder();
    out.append("q:").append(queryKey == null ? "" : queryKey).append('\n');
    out.append("f:").append(format == null ? "" : format.toUpperCase(Locale.ROOT)).append('\n');
    out.append("a:").append(actor == null ? "" : actor).append('\n');
    appendValue(out, sort(query));
    return out.toString();
  }

  @SuppressWarnings("unchecked")
  private static Object sort(Object value) {
    if (value instanceof Map<?, ?> map) {
      java.util.TreeMap<String, Object> ordered = new java.util.TreeMap<>();
      map.forEach((k, v) -> ordered.put(String.valueOf(k), sort(v)));
      return ordered;
    }
    if (value instanceof Iterable<?> list && !(value instanceof CharSequence)) {
      java.util.ArrayList<Object> copy = new java.util.ArrayList<>();
      for (Object item : list) copy.add(sort(item));
      return copy;
    }
    return value;
  }

  private static void appendValue(StringBuilder out, Object value) {
    if (value == null) {
      out.append("null");
    } else if (value instanceof java.util.Map<?, ?> map) {
      out.append('{');
      boolean first = true;
      for (var entry : map.entrySet()) {
        if (!first) out.append(',');
        first = false;
        out.append(jsonString(String.valueOf(entry.getKey()))).append(':');
        appendValue(out, entry.getValue());
      }
      out.append('}');
    } else if (value instanceof Iterable<?> list && !(value instanceof CharSequence)) {
      out.append('[');
      boolean first = true;
      for (Object item : list) {
        if (!first) out.append(',');
        first = false;
        appendValue(out, item);
      }
      out.append(']');
    } else if (value instanceof Boolean || value instanceof Number) {
      out.append(value);
    } else {
      out.append(jsonString(String.valueOf(value)));
    }
  }

  private static String jsonString(String raw) {
    return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  @Transactional
  public ExportJob approve(long id, boolean approve, String actor) {
    long tenant = tenant();
    if (approvalStore.decide(tenant, id, actor, approve) == 1) {
      ExportJob decided = currentApproval(tenant, id);
      // Deliberately not recordOutcome: a failed decision audit rolls back the CAS too.
      audit.record(actor, approve ? "EXPORT_APPROVED" : "EXPORT_REJECTED", decided.getQueryKey(),
          "exportJobId=" + id);
      commitHooks.register(LegacyApprovalHint.child(tenant, id, LegacyApprovalHint.Kind.APPROVAL_DECIDED,
          approve ? LegacyApprovalHint.Outcome.APPROVED : LegacyApprovalHint.Outcome.REJECTED));
      if (approve) {
        sourceDispatcher.afterCommit(new ApprovedReceipt(tenant, id));
      } else {
        sourceDispatcher.afterCommit(new RejectedReceipt(tenant, id));
        commitHooks.register(LegacyApprovalHint.child(tenant, id,
            LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.REJECTED));
        sourceDispatcher.afterCommit(new RejectedTerminalReceipt(tenant, id));
      }
      return decided;
    }
    return classifyApproval(tenant, id, actor, approve);
  }

  private ExportJob currentApproval(long tenant, long id) {
    return approvalStore.locked(tenant, id).orElseThrow(LegacyExportApprovalException::notFound);
  }

  /** Ordered after a zero-row CAS; no branch writes a row, timestamp, or audit. */
  private ExportJob classifyApproval(long tenant, long id, String actor, boolean approve) {
    ExportJob job = currentApproval(tenant, id);
    String status = job.getStatus();
    String state = job.getApprovalState();
    if (ExportJob.PENDING_APPROVAL.equals(status) && "PENDING".equals(state)) {
      if (Objects.equals(actor, job.getRequestedBy()))
        throw LegacyExportApprovalException.selfApproval();
      throw LegacyExportApprovalException.inconsistent(status, state);
    }
    String requestedState = approve ? "APPROVED" : "REJECTED";
    if (legalApprovalPair(status, state) && requestedState.equals(state)) return job;
    // Current LR-02 R1/PD-11: an already-expired verdict is a 200 no-op in both directions.
    if (ExportJob.REJECTED.equals(status) && "EXPIRED".equals(state)) return job;
    if (legalApprovalPair(status, state) && ("APPROVED".equals(state) || "REJECTED".equals(state)))
      throw LegacyExportApprovalException.conflict();
    if (Set.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "EXPIRED").contains(status)
        && "NOT_REQUIRED".equals(state)) return job;
    if (!ExportJob.PENDING_APPROVAL.equals(status) && "PENDING".equals(state))
      throw LegacyExportApprovalException.conflict();
    throw LegacyExportApprovalException.inconsistent(status, state);
  }

  private static boolean legalApprovalPair(String status, String state) {
    if (ExportJob.PENDING_APPROVAL.equals(status)) return "PENDING".equals(state);
    if (ExportJob.REJECTED.equals(status)) return "REJECTED".equals(state) || "EXPIRED".equals(state);
    return Set.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "EXPIRED").contains(status)
        && ("APPROVED".equals(state) || "NOT_REQUIRED".equals(state));
  }

  /** Executes a queued export. Called by the worker, never on a web request thread. */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  public ExportJob run(long id) {
    ExportJob job = get(id);
    if (!Set.of(ExportJob.PENDING, ExportJob.FAILED).contains(job.getStatus())) return job;
    if (jobs.claim(tenant(), id, Instant.now()) != 1) {
      // tx1 has committed/returned; only its zero-row path starts the independent expiry tx2.
      approvalExpiry.expireIfDue(job.getTenantId(), id);
      // The pre-claim JPA entity can remain cached across the independent expiry commit.
      return approvalStore.current(job.getTenantId(), id)
          .orElseThrow(() -> new IllegalArgumentException("Export job not found"));
    }
    // The pre-claim entity may be stale, including when a caller has a bound persistence context.
    ExportJob claimed;
    try {
      claimed = approvalStore.current(job.getTenantId(), id)
          .orElseThrow(() -> new IllegalStateException("Claimed export unavailable"));
    } catch (RuntimeException e) {
      return failSubject(job.getTenantId(), id, "EXPORT_SUBJECT_REVIEW_UNAVAILABLE", System.nanoTime());
    }
    if (!ExportJob.RUNNING.equals(claimed.getStatus())) return claimed;
    try (var context =
        new BackgroundExecutionContext(claimed.getTenantId(), null, null, claimed.getRequestedBy())) {
      return runClaimed(claimed);
    }
  }

  private ExportJob runClaimed(ExportJob job) {
    long id = job.getId();
    long started = System.nanoTime();
    try {
      var request = executionSubject.parse(job.getQueryJson());
      Map<String, Object> parameters = request.parameters();
      Long gameId = request.scope().gameId();
      Long environmentId = request.scope().environmentId();
      Long zoneId = request.scope().zoneId();
      TenantContext.setGame(gameId);
      TenantContext.setEnvironment(environmentId);
      TenantContext.setZone(zoneId);
      TenantContext.setActor(job.getRequestedBy());
      var decision = executionSubject.review(job.getTenantId(), job.getRequestedBy(), request.scope(),
          SecurityContextHolder.getContext().getAuthentication());
      if (decision != LegacyExportExecutionSubjectService.Decision.ALLOWED)
        throw new SubjectReviewFailure(decision == LegacyExportExecutionSubjectService.Decision.UNAVAILABLE
            ? "EXPORT_SUBJECT_REVIEW_UNAVAILABLE" : "EXPORT_SUBJECT_NOT_AUTHORIZED");
      Object selected = parameters.remove("_exportFields");
      Set<String> permitted =
          selected instanceof Collection<?> fields
              ? new HashSet<>(fields.stream().map(String::valueOf).toList())
              : new HashSet<>();
      String source = Objects.toString(parameters.remove("_sourceRef"), "");
      // One resolution for the whole run: checks, scope, fields, execution and receipt share it.
      ResolvedDefinition definition = queries.resolveForExport(job.getQueryKey());
      if (!definition.exportAllowed() || !Objects.equals(source, definition.sourceRef()))
        throw new IllegalStateException("Export query changed; request a new export");
      queries.assertPublished(definition);
      LegacyArtifactScope scope = new LegacyArtifactScope(gameId, environmentId, zoneId);
      queries.assertDefinitionScope(definition, scope);
      queries.assertFieldsViewable(definition);
      permitted.retainAll(
          fieldPolicies.exportableFields(
              definition.sourceRef(), queries.selectedFields(definition)));
      if (permitted.isEmpty()) throw new IllegalStateException("No exportable fields");
      // Snapshot exactly what execution receives: the private request keys are already removed.
      Map<String, Object> generationRequest = new LinkedHashMap<>(parameters);
      ResolvedQueryPage result = queries.runResolved(definition, tenant(), scope, parameters);
      QueryEngineService.QueryPage page = result.page();
      List<String> columns = page.columns().stream().filter(permitted::contains).toList();
      if (columns.isEmpty()) throw new IllegalStateException("No exportable fields");
      String artifactSource = result.definition().sourceRef();
      // One immutable rule per column for the whole artifact, captured before the first row. The
      // plan is also the in-memory source for future artifact facts; it is never re-read afterwards.
      ExportProjectionPlan plan = projection.plan(artifactSource, columns);
      Map<String, Object> executionHints = executionHints(definition, page, columns);
      List<Map<String, Object>> rows = new ArrayList<>();
      for (Map<String, Object> row : page.rows()) {
        Map<String, Object> projected = new LinkedHashMap<>();
        columns.forEach(column -> projected.put(column, row.get(column)));
        rows.add(projection.apply(plan, projected));
      }
      ExportJob completed =
          writeArtifact(
              job,
              definition,
              plan,
              columns,
              rows,
              generationRequest,
              executionHints,
              scope);
      recordOutcome(completed, started);
      return completed;
    } catch (LegacyExportExecutionSubjectService.InvalidSubject e) {
      return failSubject(job.getTenantId(), id, "EXPORT_SUBJECT_NOT_AUTHORIZED", started);
    } catch (SubjectReviewFailure e) {
      return failSubject(job.getTenantId(), id, e.getMessage(), started);
    } catch (RuntimeException e) {
      ExportJob failed = failUnlessSucceeded(job.getTenantId(), id, e.getMessage());
      recordOutcome(failed, started);
      return failed;
    }
  }

  private static final class SubjectReviewFailure extends RuntimeException {
    SubjectReviewFailure(String reason) { super(reason); }
  }

  private ExportJob failSubject(long tenantId, long id, String reason, long started) {
    int changed;
    try {
      changed = failureWriter.markFailed(tenantId, id, reason);
    } catch (RuntimeException failure) {
      // The failure could contain SQL, parameters or connection details; never propagate them.
      throw new IllegalStateException("EXPORT_SUBJECT_REVIEW_UNAVAILABLE");
    }
    if (changed == 1) {
      try {
        metrics.recordExport(false, Duration.ofNanos(System.nanoTime() - started));
      } catch (RuntimeException ignored) {
        // Metrics are best effort; do not expose a subject-review failure through diagnostics.
      }
      var previous = TenantContext.snapshot();
      try {
        TenantContext.setGame(null);
        TenantContext.setEnvironment(null);
        TenantContext.setZone(null);
        TenantContext.setTrace(null);
        TenantContext.setActor("export-worker");
        audit.record("export-worker", "EXPORT_FAILED", "export-job:" + id, "reason=" + reason);
      } catch (RuntimeException ignored) {
        org.slf4j.LoggerFactory.getLogger(ExportJobService.class)
            .warn("Could not record export subject rejection for job {}", id);
      } finally {
        previous.restore();
      }
    }
    try {
      return approvalStore.current(tenantId, id)
          .orElseThrow(() -> new IllegalStateException("EXPORT_SUBJECT_REVIEW_UNAVAILABLE"));
    } catch (RuntimeException failure) {
      throw new IllegalStateException("EXPORT_SUBJECT_REVIEW_UNAVAILABLE");
    }
  }

  private ExportJob writeArtifact(
      ExportJob job,
      ResolvedDefinition definition,
      ExportProjectionPlan plan,
      List<String> columns,
      List<Map<String, Object>> rows,
      Map<String, Object> generationRequest,
      Map<String, Object> executionHints,
      LegacyArtifactScope scope) {
    long id = job.getId();
    String watermark = "tenant-" + tenant() + "-export-" + id;
    String objectKey =
        "exports/"
            + tenant()
            + "/"
            + id
            + "-"
            + UUID.randomUUID()
            + "."
            + job.getFormat().toLowerCase(Locale.ROOT);
    byte[] document = ExportDocument.encode(job.getFormat(), columns, rows, watermark);
    // Relation capture and the capture draft are deterministic: both fail before any object write.
    LegacyExportArtifactFacts.ArtifactScope capturedScope = scopeCapture.capture(tenant(), scope);
    LegacyExportArtifactDraft draft =
        artifactFactory.capture(
            job,
            definition,
            plan,
            columns,
            generationRequest,
            executionHints,
            capturedScope,
            objectKey,
            watermark,
            document,
            rows.size());
    try (var reservation = quotas.reserve(rows.size())) {
      objectStore.put(objectKey, document, ExportDocument.contentType(job.getFormat()));
      String token = UUID.randomUUID().toString().replace("-", "");
      ExportJob completed = completion.complete(tenant(), id, draft, token);
      reservation.commit();
      return completed;
    }
  }

  /**
   * Known, non-replayable execution hints: the normalized page/pageSize the receipt reports, the
   * candidate and final column lists, and the connector kind. This is deliberately not a full SQL
   * statement, a remote request or a result-size claim.
   */
  private static Map<String, Object> executionHints(
      ResolvedDefinition definition, QueryEngineService.QueryPage page, List<String> columns) {
    Map<String, Object> hints = new LinkedHashMap<>();
    hints.put("page", page.page());
    hints.put("pageSize", page.pageSize());
    hints.put(
        "candidateColumns",
        page.columns() == null ? List.of() : List.copyOf(page.columns()));
    hints.put("columns", List.copyOf(columns));
    hints.put("connector", definition.sourceKind().name());
    return hints;
  }

  private void recordOutcome(ExportJob job, long started) {
    // Observability failures must not turn a committed artifact into a retryable job.
    try {
      metrics.recordExport(
          ExportJob.SUCCEEDED.equals(job.getStatus()),
          Duration.ofNanos(System.nanoTime() - started));
      audit.record(
          job.getRequestedBy(),
          "EXPORT_" + job.getStatus(),
          job.getQueryKey(),
          "exportJobId=" + job.getId() + ",rows=" + job.getRowCount());
    } catch (RuntimeException failure) {
      org.slf4j.LoggerFactory.getLogger(ExportJobService.class)
          .warn("Could not record export outcome for job {}", job.getId(), failure);
    }
  }

  /**
   * Single facade for the token entrypoint. Only the locator is supplied here; P re-reads the
   * caller, tenant, token, job, facts, current definition and subject scope on every request.
   */
  public LegacyExportDownloadReadService.Content download(String token) {
    return downloads.read(tenant(), new LegacyExportDownloadLocator.ByToken(token));
  }

  /** Single facade for the id entrypoint; format and bytes come from the same P/R/C result. */
  public LegacyExportDownloadReadService.Content content(long id) {
    return downloads.read(tenant(), new LegacyExportDownloadLocator.ById(id));
  }

  public List<ExportJob> list() {
    return jobs.findByTenantIdOrderByCreatedAtDesc(tenant());
  }

  public ExportJob get(long id) {
    return jobs.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Export job not found"));
  }

  public List<ExportJob> pending() {
    return jobs.findByStatus(ExportJob.PENDING);
  }

  /**
   * Fails the claimed job through the database predicate that still sees it RUNNING with no
   * completed artifact binding, then re-reads the row.
   *
   * <p>A failure raised after a committed completion (a duplicate call, a later observation or a
   * retry) must never rewrite a SUCCEEDED row, its object key, token, row count or facts link back
   * to FAILED; the same holds for an EXPIRED or REJECTED row. The database decides the winner, so no
   * stale entity is merged and no read-then-save window is left open.
   */
  ExportJob failUnlessSucceeded(long tenantId, long id, String reason) {
    failureWriter.markFailed(tenantId, id, reason);
    return approvalStore.current(tenantId, id)
        .orElseThrow(() -> new IllegalArgumentException("Export job not found"));
  }

  private String write(Object value) {
    try {
      return new com.fasterxml.jackson.databind.ObjectMapper()
          .writeValueAsString(value == null ? Map.of() : value);
    } catch (Exception e) {
      throw new IllegalArgumentException("Export query is not serializable");
    }
  }

}
