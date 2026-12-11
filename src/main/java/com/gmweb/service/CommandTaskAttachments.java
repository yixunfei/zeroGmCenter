package com.gmweb.service;

import com.gmweb.model.OperationTask;
import com.gmweb.model.User;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.TenantContext;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Associates uploaded text with a command while keeping file reads outside the executor. */
@Service
public class CommandTaskAttachments {
  static final String SCHEMA_MARKER = "x-gmweb-attachment";
  private final JdbcTemplate jdbc;
  private final PageAttachmentService files;
  private final OperationTaskRepository tasks;
  private final CommandTaskAccess access;
  private final UserRepository users;
  private final AuditService audit;

  public record Entry(String field, String filename, int bytes, boolean downloadAvailable) {}
  private record Reference(String field, UUID id) {}
  private record Reader(boolean approver, Long ownerId) {
    boolean canDownload(long uploaderId) {
      return approver || Objects.equals(ownerId, uploaderId);
    }
  }

  public CommandTaskAttachments(JdbcTemplate jdbc, PageAttachmentService files, OperationTaskRepository tasks,
      CommandTaskAccess access, UserRepository users, AuditService audit) {
    this.jdbc = jdbc;
    this.files = files;
    this.tasks = tasks;
    this.access = access;
    this.users = users;
    this.audit = audit;
  }

  static void validateSchema(Map<String, Object> schema) {
    if (!(schema.get("properties") instanceof Map<?, ?> properties)) return;
    properties.forEach((name, value) -> {
      if (value instanceof Map<?, ?> field && field.containsKey(SCHEMA_MARKER)
          && (!Boolean.TRUE.equals(field.get(SCHEMA_MARKER)) || !"string".equals(field.get("type"))
              || field.containsKey("default") || !name.toString().matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}")))
        throw new IllegalArgumentException("附件字段必须声明为无默认值的字符串：" + name);
    });
  }

  void checkPreview(Map<String, Object> schema, Map<String, Object> payload) {
    for (Reference reference : references(schema, payload)) resolve(reference, false);
  }

  void link(OperationTask task, Map<String, Object> schema, Map<String, Object> payload) {
    List<Reference> references = references(schema, payload);
    if (references.isEmpty()) return;
    var scope = TenantContext.snapshot();
    if (!Objects.equals(task.getGameId(), scope.gameId()) || !Objects.equals(task.getEnvironmentId(), scope.environmentId())
        || !Objects.equals(task.getZoneId(), scope.zoneId()))
      throw new IllegalArgumentException("请在任务的完全相同范围上传附件");
    for (Reference reference : references.stream().sorted(Comparator.comparing(ref -> ref.id().toString())).toList()) {
      var file = resolve(reference, true);
      jdbc.update("""
          INSERT INTO command_task_attachments (task_id, field_name, attachment_id, owner_id, filename, bytes_count, sha256)
          VALUES (?, ?, ?, ?, ?, ?, ?)
          """, task.getId(), reference.field(), reference.id().toString(), file.ownerId(), file.filename(), file.bytes(), file.sha256());
    }
  }

  @Transactional(readOnly = true)
  public List<Entry> list(long id) {
    OperationTask task = tasks.findByTenantIdAndId(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("Command task not found"));
    access.require(task, "command:read");
    Reader reader = reader(task, authentication());
    return jdbc.query("""
        SELECT field_name, attachment_id, owner_id, filename, bytes_count
        FROM command_task_attachments WHERE task_id=? ORDER BY field_name
        """, (rs, row) -> new Entry(rs.getString("field_name"), rs.getString("filename"), rs.getInt("bytes_count"),
        rs.getString("attachment_id") != null && reader.canDownload(rs.getLong("owner_id"))), id);
  }

  @Transactional
  public Optional<PageAttachmentService.Download> download(long id, String field) {
    OperationTask task = tasks.lockCommand(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("Command task not found"));
    Authentication actor = authentication();
    Reader reader = reader(task, actor);
    if (!reader.approver() && reader.ownerId() == null) throw unavailable();
    // Authorize against small metadata before reading bytes.
    var owner = jdbc.queryForList("SELECT owner_id FROM command_task_attachments WHERE task_id=? AND field_name=?",
        Long.class, id, field);
    if (owner.isEmpty()) return Optional.empty();
    if (!reader.canDownload(owner.get(0))) throw unavailable();
    var download = jdbc.query("""
        SELECT file.filename, file.content FROM command_task_attachments link
        JOIN page_attachments file ON file.id=link.attachment_id
        WHERE link.task_id=? AND link.field_name=?
        """, (rs, row) -> new PageAttachmentService.Download(rs.getString("filename"), rs.getBytes("content")), id, field)
        .stream().findFirst();
    if (download.isPresent())
      audit.record(actor.getName(), "COMMAND_ATTACHMENT_DOWNLOADED", String.valueOf(id), "field=" + field);
    return download;
  }

  private Reader reader(OperationTask task, Authentication actor) {
    if (!OperationTask.PENDING_APPROVAL.equals(task.getStatus())) return new Reader(false, null);
    if (access.covers(task, "command:approve")) return new Reader(true, null);
    if (!access.covers(task, "command:submit")) return new Reader(false, null);
    return new Reader(false, users.findByUsernameAndTenantId(actor.getName(), task.getTenantId())
        .filter(User::isEnabled).map(User::getId).orElse(null));
  }

  private PageAttachmentService.OwnedAttachment resolve(Reference reference, boolean lock) {
    return files.ownedActive(authentication(), reference.id(), lock)
        .orElseThrow(() -> new IllegalArgumentException("附件已失效或不属于当前申请范围：" + reference.field()));
  }

  private static List<Reference> references(Map<String, Object> schema, Map<String, Object> payload) {
    List<Reference> references = new ArrayList<>();
    if (!(schema.get("properties") instanceof Map<?, ?> properties)) return references;
    properties.forEach((name, spec) -> {
      if (!(spec instanceof Map<?, ?> field) || !Boolean.TRUE.equals(field.get(SCHEMA_MARKER)) || !payload.containsKey(name))
        return;
      if (!(payload.get(name) instanceof String text)
          || !text.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
        throw new IllegalArgumentException("附件字段需要上传后的标识：" + name);
      references.add(new Reference(name.toString(), UUID.fromString(text)));
    });
    return references;
  }

  private static Authentication authentication() {
    return SecurityContextHolder.getContext().getAuthentication();
  }

  private static AccessDeniedException unavailable() {
    return new AccessDeniedException("附件原文仅供待审任务的上传者和审批人查看");
  }
}
