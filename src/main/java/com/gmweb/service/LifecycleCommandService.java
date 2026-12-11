package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.LifecycleCommand;
import com.gmweb.repo.LifecycleCommandRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

/** Persists and drives lifecycle commands. HTTP controllers may enqueue commands without executing them. */
@Service
public class LifecycleCommandService {
  private static final String PAGE_BASE_VERSION = "pageBaseVersion";
  private static final Map<String, Set<String>> ACTIONS = Map.of(
      "config", Set.of("PUBLISH", "ROLLBACK", "CANARY"),
      "branding", Set.of("PUBLISH", "ROLLBACK"),
      "plugin", Set.of("INSTALL", "UPGRADE", "ENABLE", "DISABLE", "UNINSTALL"));
  private final LifecycleCommandRepository commands;
  private final OutboxService outbox;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final DynamicApiConfigService config;
  private final TenantBrandingService branding;
  private final PluginLifecycleService plugin;
  private final WorkflowService workflows;

  public LifecycleCommandService(LifecycleCommandRepository commands, OutboxService outbox, AuditService audit,
      ObjectMapper mapper, DynamicApiConfigService config, TenantBrandingService branding, PluginLifecycleService plugin,
      WorkflowService workflows) {
    this.commands=commands; this.outbox=outbox; this.audit=audit; this.mapper=mapper;
    this.config=config; this.branding=branding; this.plugin=plugin; this.workflows=workflows;
  }

  private long tenant() { return TenantContext.require(); }

  @Transactional
  public LifecycleCommand submit(String resourceKind, String action, String resourceId, String expectedRevision,
      Map<String,Object> payload, String commandKey, String actor, String traceId) {
    if (commandKey == null || commandKey.isBlank()) throw new IllegalArgumentException("command key is required");
    String kind = Objects.toString(resourceKind, "").toLowerCase(Locale.ROOT);
    String op = Objects.toString(action, "").toUpperCase(Locale.ROOT);
    if (!ACTIONS.containsKey(kind) || !ACTIONS.get(kind).contains(op)) throw new IllegalArgumentException("Lifecycle action is not allowed");
    long t = tenant();
    Map<String, Object> request = payload == null ? Map.of() : payload;
    boolean pageRelease = "config".equals(kind) && PageReleaseService.KIND.equals(request.get("kind"))
        && Set.of("PUBLISH", "ROLLBACK").contains(op);
    String json = write(request);
    Optional<LifecycleCommand> prior = commands.findByTenantIdAndCommandKey(t, commandKey);
    if (prior.isPresent()) {
      if (!Objects.equals(prior.get().getResourceKind(), kind) || !Objects.equals(prior.get().getAction(), op)
          || !Objects.equals(prior.get().getResourceId(), resourceId) || !Objects.equals(prior.get().getExpectedRevision(), expectedRevision)
          || !samePayload(prior.get().getPayload(), json, pageRelease))
        throw new OperationConflictException("Command key was already used for a different request");
      return prior.get();
    }
    if (pageRelease && ("PUBLISH".equals(op) ? expectedRevision == null : !request.containsKey("version"))) {
      Map<String, Object> pinned = new LinkedHashMap<>(request);
      pinned.put(PAGE_BASE_VERSION, config.pageDraftVersion(number(resourceId, request.get("resourceId"))));
      json = write(pinned);
    }
    LifecycleCommand c = new LifecycleCommand(); c.setTenantId(t); c.setCommandKey(commandKey);
    c.setResourceKind(kind); c.setAction(op); c.setResourceId(resourceId); c.setExpectedRevision(expectedRevision);
    c.setPayload(json); c.setActor(actor); c.setTraceId(traceId); c.setStatus("QUEUED");
    LifecycleCommand saved = commands.saveAndFlush(c);
    var workflow = workflows.startLifecycle(commandKey, kind, op, actor, traceId);
    saved.setWorkflowInstanceId(workflow.getId());
    saved = commands.save(saved);
    outbox.enqueue("lifecycle-command", String.valueOf(saved.getId()), "LIFECYCLE_COMMAND_EXECUTE",
        Map.of("commandId", saved.getId(), "workflowInstanceId", workflow.getId(), "resourceKind", kind, "action", op), "lifecycle-command:" + commandKey, actor, traceId);
    audit.record(actor, "COMMAND_ACCEPTED", kind + ":" + Objects.toString(resourceId, ""), "commandId=" + saved.getId() + ",action=" + op);
    return saved;
  }

  public LifecycleCommand submit(String resourceKind, String action, Long resourceId, String expectedRevision,
      Map<String,Object> payload, String commandKey, String actor, String traceId) {
    return submit(resourceKind, action, resourceId == null ? null : String.valueOf(resourceId), expectedRevision, payload, commandKey, actor, traceId);
  }

  private boolean samePayload(String saved, String requested, boolean pageRelease) {
    if (!pageRelease) return Objects.equals(saved, requested);
    Map<String, Object> original = read(saved);
    original.remove(PAGE_BASE_VERSION);
    return original.equals(read(requested));
  }

  public LifecycleCommand get(long id) { return commands.findByTenantIdAndId(tenant(), id)
      .orElseThrow(() -> new IllegalArgumentException("Lifecycle command not found")); }

  public LifecycleCommand getConfigRelease(String kind, long resourceId, long commandId) {
    LifecycleCommand command = get(commandId);
    if (!"config".equals(command.getResourceKind()) || !Set.of("PUBLISH", "ROLLBACK").contains(command.getAction())
        || !String.valueOf(resourceId).equals(command.getResourceId())
        || !kind.equals(read(command.getPayload()).get("kind")))
      throw new IllegalArgumentException("Lifecycle command not found");
    return command;
  }
  public List<LifecycleCommand> list() { return commands.findByTenantIdOrderByCreatedAtDesc(tenant()); }
  public List<LifecycleCommand> listAllQueued() { return commands.findByStatus("QUEUED"); }

  /**
   * Runs a command outside any surrounding transaction. The business executor opens its own
   * transaction, so a failing action rolls back only its own side effects instead of also
   * discarding the command status transition we need to observe.
   */
  public LifecycleCommand execute(long id) {
    LifecycleCommand c = get(id);
    if (Set.of("SUCCEEDED", "COMPENSATED").contains(c.getStatus())) return c;
    if (Set.of("MANUAL_REVIEW", "DEAD_LETTER").contains(c.getStatus())) throw new IllegalArgumentException("Command requires review before execution");
    c = markRunning(id);
    workflows.markLifecycleStatus(c.getWorkflowInstanceId(), "RUNNING", null);
    try {
      dispatch(c);
      LifecycleCommand succeeded = markSucceeded(id, c.getAction(), c.getActor());
      workflows.markLifecycleStatus(succeeded.getWorkflowInstanceId(), "SUCCEEDED", null);
      return succeeded;
    } catch (IllegalArgumentException | OperationConflictException e) {
      return fail(id, "PERMANENT", e);
    } catch (DataAccessException e) {
      return fail(id, "RETRYABLE", e);
    } catch (RuntimeException e) {
      return fail(id, "UNKNOWN", e);
    }
  }

  @Transactional
  public LifecycleCommand markRunning(long id) {
    LifecycleCommand c = get(id);
    c.setStatus("RUNNING"); c.setAttemptCount(c.getAttemptCount() + 1);
    LifecycleCommand saved = commands.saveAndFlush(c);
    audit.record(c.getActor(), "COMMAND_STARTED", String.valueOf(id), "attempt=" + c.getAttemptCount());
    return saved;
  }

  @Transactional
  public LifecycleCommand markSucceeded(long id, String action, String actor) {
    LifecycleCommand c = get(id);
    c.setStatus("SUCCEEDED"); c.setFailureClass(null); c.setLastError(null); c.setResult("completed");
    LifecycleCommand saved = commands.saveAndFlush(c);
    audit.record(actor, "COMMAND_SUCCEEDED", String.valueOf(id), "action=" + action);
    return saved;
  }

  @Transactional
  public LifecycleCommand retry(long id) {
    LifecycleCommand c=get(id);
    if (!Set.of("FAILED", "RETRY_WAIT").contains(c.getStatus())) return c;
    if (c.getAttemptCount() >= c.getMaxAttempts()) { c.setStatus("DEAD_LETTER"); c.setCompensationState("MANUAL_REVIEW"); return commands.save(c); }
    c.setStatus("QUEUED"); c.setFailureClass(null); c.setLastError(null); LifecycleCommand saved=commands.save(c);
    outbox.enqueue("lifecycle-command", String.valueOf(id), "LIFECYCLE_COMMAND_EXECUTE",
        Map.of("commandId", id, "resourceKind", c.getResourceKind(), "action", c.getAction()),
        "lifecycle-command:" + c.getCommandKey() + ":retry:" + (c.getAttemptCount() + 1), c.getActor(), c.getTraceId());
    audit.record(c.getActor(), "COMMAND_RETRY", String.valueOf(id), "attempt=" + c.getAttemptCount()); return saved;
  }

  @Transactional
  public LifecycleCommand manualReview(long id) {
    LifecycleCommand c=get(id);
    if ("MANUAL_REVIEW".equals(c.getStatus())) return c;
    if (!Set.of("FAILED", "RETRY_WAIT", "DEAD_LETTER", "RUNNING").contains(c.getStatus())) throw new IllegalArgumentException("Command cannot enter manual review");
    c.setStatus("MANUAL_REVIEW"); LifecycleCommand saved=commands.save(c);
    workflows.markLifecycleStatus(saved.getWorkflowInstanceId(), "MANUAL_REVIEW", saved.getLastError());
    audit.record(c.getActor(), "COMMAND_MANUAL_REVIEW", String.valueOf(id), "failureClass=" + c.getFailureClass()); return saved;
  }

  @Transactional
  public LifecycleCommand compensate(long id) {
    LifecycleCommand c=get(id);
    if ("COMPENSATED".equals(c.getStatus())) return c;
    if (!Set.of("FAILED", "MANUAL_REVIEW", "SUCCEEDED").contains(c.getStatus())) throw new IllegalArgumentException("Command cannot be compensated");
    // Lifecycle dispatchers are transactional: a failed dispatch rolls back its
    // resource mutation. Therefore a permanent failure has a verified no-side-effect
    // compensation path; do not claim success for retryable/unknown failures.
    if (!"PERMANENT".equals(c.getFailureClass())) throw new IllegalArgumentException("Compensation requires a verified permanent failure");
    c.setCompensationState("COMPLETED"); c.setStatus("COMPENSATED"); c.setResult("no side effects persisted; compensation not required"); LifecycleCommand saved=commands.save(c);
    workflows.markLifecycleStatus(saved.getWorkflowInstanceId(), "COMPENSATED", saved.getResult());
    audit.record(c.getActor(), "COMMAND_COMPENSATED", String.valueOf(id), "automatic=false,noSideEffects=true"); return saved;
  }

  private void dispatch(LifecycleCommand c) {
    Map<String,Object> p=read(c.getPayload()); String kind=c.getResourceKind(); String action=c.getAction();
    long id=0L;
    if ("config".equals(kind) || ("plugin".equals(kind) && !"INSTALL".equals(action))) {
      id=number(c.getResourceId(), p.get("resourceId"));
    }
    if ("config".equals(kind)) {
      String configKind = String.valueOf(p.getOrDefault("kind", "api-definitions"));
      if ("PUBLISH".equals(action)) {
        config.publish(configKind, id, c.getActor(), version(configKind, p.getOrDefault(PAGE_BASE_VERSION, c.getExpectedRevision())), c.getId());
      } else {
        long revision = Long.parseLong(String.valueOf(p.getOrDefault("revision", c.getExpectedRevision())));
        if ("ROLLBACK".equals(action)) {
          config.rollback(configKind, id, revision, c.getActor(), version(configKind, p.getOrDefault(PAGE_BASE_VERSION, p.get("version"))), c.getId());
        }
        else config.setCanary(configKind, id, revision, Integer.parseInt(String.valueOf(p.getOrDefault("percent", 0))), c.getActor());
      }
    } else if ("branding".equals(kind)) {
      long revision=Long.parseLong(String.valueOf(p.getOrDefault("revision", c.getExpectedRevision())));
      if ("PUBLISH".equals(action)) branding.publish(revision, c.getActor()); else branding.rollback(revision, c.getActor());
    } else {
      if ("INSTALL".equals(action)) plugin.install(String.valueOf(p.get("pluginKey")), String.valueOf(p.get("version")), c.getCommandKey(), c.getActor());
      else if ("UPGRADE".equals(action)) plugin.upgrade(id, String.valueOf(p.get("version")), c.getActor());
      else if ("ENABLE".equals(action)) plugin.enable(id, c.getActor()); else if ("DISABLE".equals(action)) plugin.disable(id, c.getActor()); else plugin.uninstall(id, c.getActor());
    }
  }

  private static Long version(String kind, Object value) {
    return PageReleaseService.KIND.equals(kind) && value != null ? Long.valueOf(value.toString()) : null;
  }
  private LifecycleCommand fail(long id,String classification,RuntimeException e) {
    LifecycleCommand c=get(id); c.setFailureClass(classification); c.setLastError(Objects.toString(e.getMessage(), "command failed")); boolean retryable="RETRYABLE".equals(classification)||"UNKNOWN".equals(classification); c.setStatus(retryable && c.getAttemptCount() < c.getMaxAttempts() ? "RETRY_WAIT" : (retryable ? "DEAD_LETTER" : "FAILED")); if("DEAD_LETTER".equals(c.getStatus())) c.setCompensationState("MANUAL_REVIEW"); LifecycleCommand saved=commands.saveAndFlush(c); workflows.markLifecycleStatus(saved.getWorkflowInstanceId(), "FAILED", saved.getLastError()); audit.record(c.getActor(), "COMMAND_FAILED", String.valueOf(c.getId()), "failureClass=" + classification + ",status=" + c.getStatus()); return saved; }
  private long number(String a,Object b) { try { return Long.parseLong(a == null ? String.valueOf(b) : a); } catch(Exception e) { throw new IllegalArgumentException("resourceId is required"); } }
  private Map<String,Object> read(String s) { try { return mapper.readValue(s == null ? "{}" : s, Map.class); } catch(Exception e) { throw new IllegalArgumentException("Command payload is invalid"); } }
  private String write(Object x) { try { return mapper.writeValueAsString(x); } catch(Exception e) { throw new IllegalArgumentException("Command payload is invalid"); } }
}
