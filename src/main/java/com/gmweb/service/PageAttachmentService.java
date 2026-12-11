package com.gmweb.service;

import com.gmweb.model.User;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/** Stores bounded text files with an exact owner and request scope. */
@Service
public class PageAttachmentService {
  private static final String ACTIVE_OWNER =
      "id=? AND tenant_id=? AND owner_id=? AND game_id=? AND environment_id=? AND zone_id=?";
  private static final String PENDING_LINK = """
      SELECT link.task_id FROM command_task_attachments link
      JOIN operation_tasks task ON task.id=link.task_id
      WHERE task.status='PENDING_APPROVAL' AND link.attachment_id=
      """;
  private static final String HELD = "EXISTS (" + PENDING_LINK + "page_attachments.id)";
  private static final int MULTIPART_CONTENT_CEILING = 8 * 1024 * 1024;
  private final JdbcTemplate jdbc;
  private final UserRepository users;
  private final AuthorizationService authorization;
  private final AuditService audit;
  private final int maxBytes;
  private final int maxActive;
  private final long retentionSeconds;

  public record Attachment(UUID id, String filename, int bytes, String sha256, Instant expiresAt) {}
  public record Download(String filename, byte[] content) {}
  record OwnedAttachment(long ownerId, String filename, int bytes, String sha256) {}

  public PageAttachmentService(JdbcTemplate jdbc, UserRepository users, AuthorizationService authorization,
      AuditService audit, @Value("${app.page-attachments.max-bytes}") int maxBytes,
      @Value("${app.page-attachments.max-active-per-user}") int maxActive,
      @Value("${app.page-attachments.retention-seconds}") long retentionSeconds) {
    if (maxBytes < 1 || maxBytes > MULTIPART_CONTENT_CEILING || maxActive < 1 || retentionSeconds < 1)
      throw new IllegalArgumentException("Invalid page attachment limits");
    this.jdbc = jdbc;
    this.users = users;
    this.authorization = authorization;
    this.audit = audit;
    this.maxBytes = maxBytes;
    this.maxActive = maxActive;
    this.retentionSeconds = retentionSeconds;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Attachment upload(Authentication actor, MultipartFile file) {
    TenantContext.Snapshot scope = authorizedScope(actor);
    String filename = textFilename(file.getOriginalFilename());
    byte[] content = textContent(file);
    User owner = activeOwner(actor, scope, true);
    Instant now = Instant.now();
    // Upload and command linking lock the same owner row before changing the active set.
    long existing = jdbc.queryForObject(("""
        SELECT COUNT(*) FROM page_attachments
        WHERE tenant_id=? AND owner_id=? AND (expires_at>? OR %s)
        """).formatted(HELD), Long.class, scope.tenantId(), owner.getId(), Timestamp.from(now));
    if (existing >= maxActive) throw new IllegalStateException("已达到有效附件数量上限");
    UUID id = UUID.randomUUID();
    Instant expiration = now.truncatedTo(ChronoUnit.SECONDS).plusSeconds(retentionSeconds);
    String digest = sha256(content);
    jdbc.update("""
        INSERT INTO page_attachments
        (id, tenant_id, owner_id, game_id, environment_id, zone_id, filename, bytes_count, sha256, expires_at, content)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """, id.toString(), scope.tenantId(), owner.getId(), scopeKey(scope.gameId()), scopeKey(scope.environmentId()),
        scopeKey(scope.zoneId()), filename, content.length, digest, Timestamp.from(expiration), content);
    audit.record(actor.getName(), "PAGE_ATTACHMENT_UPLOADED", id.toString(), "bytes=" + content.length);
    return new Attachment(id, filename, content.length, digest, expiration);
  }

  @Transactional(readOnly = true)
  public Optional<Download> download(Authentication actor, UUID id) {
    return jdbc.query("SELECT filename, content FROM page_attachments WHERE " + ACTIVE_OWNER
            + " AND (expires_at>? OR " + HELD + ")",
        (rs, row) -> new Download(rs.getString("filename"), rs.getBytes("content")), ownerParameters(actor, id))
        .stream().findFirst();
  }

  Optional<OwnedAttachment> ownedActive(Authentication actor, UUID id, boolean lock) {
    return jdbc.query("SELECT owner_id, filename, bytes_count, sha256 FROM page_attachments WHERE "
            + ACTIVE_OWNER + " AND expires_at>?" + (lock ? " FOR UPDATE" : ""),
        (rs, row) -> new OwnedAttachment(rs.getLong("owner_id"), rs.getString("filename"),
            rs.getInt("bytes_count"), rs.getString("sha256")), ownerParameters(actor, id, lock))
        .stream().findFirst();
  }

  @Transactional
  public boolean delete(Authentication actor, UUID id) {
    Object[] parameters = ownerParameters(actor, id);
    var matches = jdbc.queryForList("SELECT expires_at FROM page_attachments WHERE " + ACTIVE_OWNER + " FOR UPDATE",
        Timestamp.class, java.util.Arrays.copyOf(parameters, parameters.length - 1));
    if (matches.isEmpty()) return false;
    if (heldForApproval(id.toString())) throw new OperationConflictException("附件正在等待命令审批");
    if (!matches.get(0).after((Timestamp) parameters[parameters.length - 1])) return false;
    jdbc.update("DELETE FROM page_attachments WHERE id=?", id.toString());
    audit.record(actor.getName(), "PAGE_ATTACHMENT_DELETED", id.toString(), "");
    return true;
  }

  @Scheduled(fixedDelayString = "${app.page-attachments.cleanup-interval-ms}", initialDelayString = "${app.page-attachments.cleanup-interval-ms}")
  @Transactional
  public void removeExpired() {
    Timestamp now = Timestamp.from(Instant.now());
    var ids = jdbc.queryForList("SELECT id FROM page_attachments WHERE expires_at<=? AND NOT " + HELD
        + " ORDER BY expires_at, id LIMIT 100", String.class, now);
    // Resolve candidates in the same lock order as command submission.
    for (String id : ids.stream().sorted().toList()) {
      var locked = jdbc.queryForList("SELECT id FROM page_attachments WHERE id=? AND expires_at<=? FOR UPDATE",
          String.class, id, now);
      if (!locked.isEmpty() && !heldForApproval(id)) jdbc.update("DELETE FROM page_attachments WHERE id=?", id);
    }
  }

  private boolean heldForApproval(String id) {
    // Locking read sees references committed while this transaction waited for the file lock.
    return !jdbc.queryForList(PENDING_LINK + "? LIMIT 1 FOR UPDATE", Long.class, id).isEmpty();
  }

  private Object[] ownerParameters(Authentication actor, UUID id) {
    return ownerParameters(actor, id, false);
  }

  private Object[] ownerParameters(Authentication actor, UUID id, boolean lock) {
    TenantContext.Snapshot scope = authorizedScope(actor);
    User owner = activeOwner(actor, scope, lock);
    return new Object[] {id.toString(), scope.tenantId(), owner.getId(), scopeKey(scope.gameId()),
        scopeKey(scope.environmentId()), scopeKey(scope.zoneId()), Timestamp.from(Instant.now())};
  }

  private TenantContext.Snapshot authorizedScope(Authentication actor) {
    TenantContext.Snapshot scope = TenantContext.snapshot();
    if (!authorization.hasResourcePermission(actor, "command:submit", scope.gameId(), scope.environmentId(), scope.zoneId()))
      throw new AccessDeniedException("Attachment permission is required");
    return scope;
  }

  private User activeOwner(Authentication actor, TenantContext.Snapshot scope, boolean lock) {
    var account = lock ? users.findForAuthentication(actor.getName())
        : users.findByUsernameAndTenantId(actor.getName(), scope.tenantId());
    return account.filter(user -> user.isEnabled() && Objects.equals(user.getTenantId(), scope.tenantId()))
        .orElseThrow(() -> new AccessDeniedException("Attachment owner is unavailable"));
  }

  private static long scopeKey(Long id) {
    return id == null ? 0 : id;
  }

  private static String textFilename(String raw) {
    String path = raw == null ? "" : raw.replace('\\', '/');
    String name = path.substring(path.lastIndexOf('/') + 1).strip();
    if (name.length() <= 4 || name.length() > 200 || !name.toLowerCase(Locale.ROOT).endsWith(".txt")
        || name.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("请选择 .txt 文本附件");
    return name;
  }

  private byte[] textContent(MultipartFile file) {
    if (file.isEmpty() || file.getSize() > maxBytes)
      throw new IllegalArgumentException("附件必须为非空且不超过 " + maxBytes + " 字节");
    try (var input = file.getInputStream()) {
      byte[] content = input.readNBytes(maxBytes + 1);
      if (content.length == 0 || content.length > maxBytes)
        throw new IllegalArgumentException("附件必须为非空且不超过 " + maxBytes + " 字节");
      var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content));
      if (text.codePoints().anyMatch(cp -> Character.isISOControl(cp) && cp != '\n' && cp != '\r' && cp != '\t'))
        throw new IllegalArgumentException("附件必须为 UTF-8 文本");
      return content;
    } catch (CharacterCodingException invalid) {
      throw new IllegalArgumentException("附件必须为 UTF-8 文本");
    } catch (IOException failure) {
      throw new IllegalArgumentException("无法读取附件");
    }
  }

  private static String sha256(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException("SHA-256 unavailable", missing);
    }
  }
}
