package com.gmweb.support;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

/** Bounded original bytes and storage limits for durable ticket evidence only. */
@Component
public class SupportEvidencePolicy {
  private static final int HARD_FILE_BYTES = 8 * 1024 * 1024;
  private final Limits limits;

  public record Limits(int maxFileBytes, int maxFilesPerTicket, long maxTicketBytes, long maxTenantBytes) {}
  record Incoming(String filename, byte[] content, String sha256) {}

  public SupportEvidencePolicy(@Value("${app.support-evidence.max-bytes}") int file,
      @Value("${app.support-evidence.max-files-per-ticket}") int count,
      @Value("${app.support-evidence.max-ticket-bytes}") long ticket,
      @Value("${app.support-evidence.max-tenant-bytes}") long tenant) {
    if (file < 1 || file > HARD_FILE_BYTES || count < 1 || count > 1000 || ticket < file || tenant < ticket || tenant > (1L << 40))
      throw new IllegalArgumentException("Invalid support evidence limits");
    this.limits = new Limits(file, count, ticket, tenant);
  }

  public Limits limits() { return limits; }

  Incoming read(MultipartFile file) {
    if (file == null || file.getSize() < 1 || file.getSize() > HARD_FILE_BYTES) throw invalid();
    String original = file.getOriginalFilename();
    if (original == null) throw invalid();
    String normalized = original.replace('\\', '/');
    String filename = SupportTicketRequests.text(normalized.substring(normalized.lastIndexOf('/') + 1), 200, true);
    if (filename.equals(".") || filename.equals("..") || filename.codePoints().anyMatch(Character::isISOControl)) throw invalid();
    try (var stream = file.getInputStream()) {
      byte[] bytes = stream.readNBytes(HARD_FILE_BYTES + 1);
      if (bytes.length < 1 || bytes.length > HARD_FILE_BYTES || bytes.length != file.getSize()) throw invalid();
      return new Incoming(filename, bytes, sha256(bytes));
    } catch (IOException failure) { throw new IllegalArgumentException("证据文件读取失败，请重新选择文件"); }
  }

  void requireCapacity(int bytes, long files, long ticketBytes, long tenantBytes) {
    if (files < 0 || ticketBytes < 0 || tenantBytes < 0) throw new IllegalStateException("证据容量需人工核对");
    if (bytes > limits.maxFileBytes()) throw new IllegalArgumentException("证据文件超过单文件大小上限");
    if (files >= limits.maxFilesPerTicket() || ticketBytes > limits.maxTicketBytes() - bytes)
      throw new IllegalStateException("工单证据已达到容量上限");
    if (tenantBytes > limits.maxTenantBytes() - bytes) throw new IllegalStateException("租户证据已达到容量上限");
  }

  static void verify(byte[] content, int expectedBytes, String expectedSha) {
    if (content == null || content.length != expectedBytes || !sha256(content).equals(expectedSha))
      throw new IllegalStateException("证据文件完整性校验失败，请人工核对");
  }
  static String sha256(byte[] bytes) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("证据摘要不可用"); }
  }
  private static IllegalArgumentException invalid() { return new IllegalArgumentException("证据文件无效、为空或超过硬上限"); }
}
