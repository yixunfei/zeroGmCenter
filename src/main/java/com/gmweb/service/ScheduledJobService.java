package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.repo.ScheduledJobRepository;
import com.gmweb.repo.ScheduledJobRunRepository;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.security.TenantContext;
import java.time.*;
import java.util.*;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ScheduledJobService {
  private static final Set<String> TYPES = Set.of("COMMAND", "EXPORT", "QUERY_REFRESH");
  private final ScheduledJobRepository jobs;
  private final ScheduledJobRunRepository runs;
  private final CommandEngineService commands;
  private final QueryEngineService queries;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final ScheduledExecutionPolicy executionPolicy;
  private final ScheduledRunProtocol protocol;
  private final ScheduledJobRecoveryService recovery;
  private final String instanceId;

  public ScheduledJobService(
      ScheduledJobRepository jobs,
      ScheduledJobRunRepository runs,
      CommandEngineService commands,
      QueryEngineService queries,
      AuditService audit,
      ObjectMapper mapper,
      ScheduledExecutionPolicy executionPolicy,
      ScheduledRunProtocol protocol,
      @org.springframework.context.annotation.Lazy ScheduledJobRecoveryService recovery,
      @org.springframework.beans.factory.annotation.Value("${app.scheduler.instance-id:local}")
          String instanceId) {
    this.jobs = jobs;
    this.runs = runs;
    this.commands = commands;
    this.queries = queries;
    this.audit = audit;
    this.mapper = mapper;
    this.executionPolicy = executionPolicy;
    this.protocol = protocol;
    this.recovery = recovery;
    this.instanceId = instanceId;
  }

  private long tenant() {
    return TenantContext.require();
  }

  public List<ScheduledJob> list() {
    return jobs.findByTenantIdOrderByJobKeyAsc(tenant());
  }

  public ScheduledJob get(long id) {
    return jobs.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Scheduled job not found"));
  }

  public List<ScheduledJobRun> history(long id) {
    get(id);
    return runs.findByTenantIdAndJobIdOrderByCreatedAtDesc(tenant(), id);
  }

  public Map<String, Object> nextRun(long id) {
    ScheduledJob job = get(id);
    return Map.of(
        "jobId",
        id,
        "nextRunAt",
        Objects.toString(job.getNextRunAt(), ""),
        "timezone",
        job.getTimezone(),
        "cron",
        job.getCronExpression());
  }

  @Transactional
  public ScheduledJob save(Long id, Map<String, Object> body, String actor) {
    ScheduledJob job = id == null ? new ScheduledJob() : get(id);
    String key = text(body, "jobKey", job.getJobKey(), 160);
    if (!key.matches("[a-z0-9][a-z0-9._-]{0,159}"))
      throw new IllegalArgumentException("jobKey is invalid");
    job.setTenantId(tenant());
    job.setJobKey(key);
    job.setName(text(body, "name", job.getName(), 160));
    job.setTaskType(text(body, "taskType", job.getTaskType(), 30).toUpperCase(Locale.ROOT));
    job.setTargetRef(text(body, "targetRef", job.getTargetRef(), 200));
    job.setCronExpression(text(body, "cronExpression", job.getCronExpression(), 120));
    job.setTimezone(
        text(body, "timezone", job.getTimezone() == null ? "UTC" : job.getTimezone(), 80));
    if (body.containsKey("enabled"))
      job.setEnabled(Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
    if (body.containsKey("maxRetries"))
      job.setMaxRetries(Integer.parseInt(String.valueOf(body.get("maxRetries"))));
    if (body.containsKey("notifyOnFailure"))
      job.setNotifyOnFailure(Boolean.parseBoolean(String.valueOf(body.get("notifyOnFailure"))));
    if (body.containsKey("approvalRequired"))
      job.setApprovalRequired(Boolean.parseBoolean(String.valueOf(body.get("approvalRequired"))));
    if (body.containsKey("idempotent"))
      job.setIdempotent(Boolean.parseBoolean(String.valueOf(body.get("idempotent"))));
    job.setGameId(nullableLong(body, "gameId", job.getGameId()));
    job.setEnvironmentId(nullableLong(body, "environmentId", job.getEnvironmentId()));
    validate(job);
    executionPolicy.validateScope(job);
    job.setStatus(job.isEnabled() ? ScheduledJob.ACTIVE : ScheduledJob.DISABLED);
    job.setNextRunAt(next(job, Instant.now()));
    if (id == null) job.setCreatedBy(actor);
    job.setUpdatedAt(Instant.now());
    ScheduledJob saved = jobs.save(job);
    audit.record(
        actor,
        id == null ? "SCHEDULED_JOB_CREATED" : "SCHEDULED_JOB_UPDATED",
        key,
        "taskType=" + job.getTaskType());
    return saved;
  }

  @Transactional
  public ScheduledJob toggle(long id, boolean enabled, String actor) {
    ScheduledJob j = get(id);
    j.setEnabled(enabled);
    j.setStatus(enabled ? ScheduledJob.ACTIVE : ScheduledJob.DISABLED);
    j.setNextRunAt(enabled ? next(j, Instant.now()) : null);
    ScheduledJob s = jobs.save(j);
    audit.record(actor, "SCHEDULED_JOB_TOGGLED", String.valueOf(id), "enabled=" + enabled);
    return s;
  }

  @Transactional
  public void delete(long id, String actor) {
    ScheduledJob j = get(id);
    jobs.delete(j);
    audit.record(actor, "SCHEDULED_JOB_DELETED", String.valueOf(id), j.getJobKey());
  }

  public ScheduledJobRun trigger(long id, String actor) {
    long runId = dispatch(get(id), actor, true).getId();
    return runs.findByTenantIdAndId(tenant(), runId).orElseThrow();
  }

  /** Reachable T8b when a definition is taken offline while CLAIMED rows are still unlinked. */
  @Transactional
  public ScheduledJob disable(long id, String actor) {
    ScheduledJob saved = toggle(id, false, actor);
    recovery.missOpenClaims(id, "definition disabled");
    return saved;
  }

  /**
   * Protocol B due dispatch: C1 (claim CAS + CLAIMED ledger) and C2 (run placeholder + ledger link
   * CAS) commit independently. A late C2 of a preempted thread loses the link CAS and rolls its
   * placeholder back; the C1/C2 window itself is repaired by T8a/T8b in the recovery sweep.
   */
  public int dispatchDue() {
    int count = 0;
    for (ScheduledJob job : jobs.findDue(Instant.now())) {
      Instant due = job.getNextRunAt();
      String owner = instanceId + ":" + Thread.currentThread().getId();
      String key = "schedule:" + job.getId() + ":" + due.toEpochMilli();
      var claim = protocol.claimWithLedger(job, due, next(job, Instant.now()), owner, key);
      if (claim.isEmpty()) continue;
      // Reload after the atomic claim to retain the incremented optimistic version.
      ScheduledJob claimed = jobs.findById(job.getId()).orElseThrow();
      dispatchClaimed(claimed, "scheduler", key, claim.get(), owner);
      count++;
    }
    return count;
  }

  public ScheduledJobRun dispatch(ScheduledJob job, String actor, boolean manual) {
    String occurrence =
        manual || job.getNextRunAt() == null
            ? UUID.randomUUID().toString()
            : String.valueOf(job.getNextRunAt().toEpochMilli());
    return dispatchManual(job, actor, "schedule:" + job.getId() + ":" + occurrence);
  }

  /** T6 cancel entry: delegates the full T6-1 → T6-i → reread → T6-1' chain to the protocol. */
  public ScheduledJobRun cancelRun(long runId, String reason, String actor) {
    return protocol.cancelRun(tenant(), runId, reason, actor);
  }

  public ScheduledJobRun resolveUnknown(long runId, long token, String outcome, String actor, String reason) {
    return protocol.resolveUnknown(tenant(), runId, token, outcome, actor, reason);
  }

  /** §10.3 manual handling of an EXPORT cancel whose wait threshold was exceeded. */
  public ScheduledJobRun resolveExportWait(long runId, String actor, String reason) {
    return protocol.resolveExportWait(tenant(), runId, actor, reason);
  }

  private ScheduledJobRun dispatchClaimed(
      ScheduledJob job, String actor, String key, com.gmweb.model.ScheduledJobClaim claim, String owner) {
    try (var context =
        new BackgroundExecutionContext(
            job.getTenantId(), job.getGameId(), job.getEnvironmentId(), job.getCreatedBy())) {
      ScheduledJobRun run;
      try {
        run = protocol.linkClaimedRun(job, key, actor, owner, claim.getId());
      } catch (ScheduledRunProtocol.LateLinkConflictException late) {
        protocol.audit(
            tenant(), "SCHED_C2_LATE_ROLLBACK", claim.getId(),
            "late C2 lost the ledger link CAS; run placeholder rolled back");
        return null;
      } catch (org.springframework.dao.DataIntegrityViolationException conflict) {
        // uq_scheduled_run_idem: the occurrence already has a run (double-fire dedup).
        return runs.findByTenantIdAndIdempotencyKey(tenant(), key).orElse(null);
      }
      executeAndBookkeep(job, run);
      return run;
    }
  }

  private ScheduledJobRun dispatchManual(ScheduledJob job, String actor, String key) {
    try (var context =
        new BackgroundExecutionContext(
            job.getTenantId(), job.getGameId(), job.getEnvironmentId(), job.getCreatedBy())) {
      Optional<ScheduledJobRun> prior = runs.findByTenantIdAndIdempotencyKey(tenant(), key);
      if (prior.isPresent()) return prior.get();
      ScheduledJobRun run;
      try {
        run = runs.save(protocol.newRun(job, key, actor, ownerName()));
      } catch (org.springframework.dao.DataIntegrityViolationException conflict) {
        return runs.findByTenantIdAndIdempotencyKey(tenant(), key).orElseThrow();
      }
      executeAndBookkeep(job, run);
      return runs.findByTenantIdAndId(tenant(), run.getId()).orElseThrow();
    }
  }

  private void executeAndBookkeep(ScheduledJob job, ScheduledJobRun run) {
    long token = run.getFencingToken();
    protocol.executeRun(job, run.getId(), token);
    ScheduledJobRun fresh = runs.findByTenantIdAndId(tenant(), run.getId()).orElseThrow();
    if (ScheduledJobRun.TERMINAL.contains(fresh.getStatus())) {
      // Fencing: only the token this thread actually holds may finish the row. A late worker
      // whose lease was reclaimed must never borrow the fresh owner's token here. A 0-row
      // result is classified by the token first: a different token is a genuine fenced drop
      // even when the new owner already recorded the terminal timestamp; only a same-token
      // terminal row that already carries finishedAt is an idempotent exit.
      if (runs.markFinished(fresh.getId(), tenant(), token, Instant.now(),
          ScheduledJobRun.TERMINAL) == 0) {
        ScheduledJobRun current = runs.findByTenantIdAndId(tenant(), run.getId()).orElseThrow();
        if (current.getFencingToken() != token || current.getFinishedAt() == null) {
          protocol.fencedDrop(current, "markFinished");
        }
      }
      if (ScheduledJobRun.FAILED.equals(fresh.getStatus()) && job.isNotifyOnFailure()) {
        protocol.notifyEvent("SCHEDULED_JOB_FAILED", job, fresh.getErrorSummary());
      }
    }
    job.setLastRunAt(Instant.now());
    job.setNextRunAt(next(job, Instant.now()));
    jobs.save(job);
  }

  private String ownerName() {
    return instanceId + ":" + Thread.currentThread().getId();
  }

  private void validate(ScheduledJob job) {
    if (!TYPES.contains(job.getTaskType()))
      throw new IllegalArgumentException("taskType is not supported");
    try {
      CronExpression.parse(job.getCronExpression());
    } catch (Exception e) {
      throw new IllegalArgumentException("cronExpression is invalid");
    }
    try {
      ZoneId.of(job.getTimezone());
    } catch (Exception e) {
      throw new IllegalArgumentException("timezone is invalid");
    }
    if (job.getMaxRetries() < 0 || job.getMaxRetries() > 20)
      throw new IllegalArgumentException("maxRetries is out of range");
    if ("COMMAND".equals(job.getTaskType())) commands.definition(job.getTargetRef());
    else queries.definition(job.getTargetRef());
  }

  private Instant next(ScheduledJob job, Instant now) {
    if (!job.isEnabled()) return null;
    ZonedDateTime next =
        CronExpression.parse(job.getCronExpression())
            .next(ZonedDateTime.ofInstant(now, ZoneId.of(job.getTimezone())));
    if (next == null) throw new IllegalArgumentException("cronExpression has no future occurrence");
    return next.toInstant();
  }

  private static String text(Map<String, Object> b, String k, String current, int max) {
    String v = b.containsKey(k) ? Objects.toString(b.get(k), "") : current;
    if (v == null || v.isBlank() || v.length() > max)
      throw new IllegalArgumentException(k + " is required");
    return v.trim();
  }

  private static Long nullableLong(Map<String, Object> b, String k, Long current) {
    if (!b.containsKey(k)) return current;
    Object v = b.get(k);
    return v == null || String.valueOf(v).isBlank() ? null : Long.valueOf(String.valueOf(v));
  }
}
