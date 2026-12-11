package com.gmweb.questions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.gmweb.model.IdempotencyRecord;
import com.gmweb.repo.IdempotencyRecordRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

/** Uses the platform receipt store in the same transaction as the saved question and its audit. */
@Component
public final class QuestionWriteReceipts {
  private final IdempotencyRecordRepository records;
  private final JdbcTemplate jdbc;
  private final ObjectWriter json;

  QuestionWriteReceipts(IdempotencyRecordRepository records, JdbcTemplate jdbc, ObjectMapper mapper) {
    this.records = records;
    this.jdbc = jdbc;
    this.json = mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
  }

  Ticket begin(long user, String key, String operation, Long target, Object request) {
    if (key == null) return null;
    if (!key.matches("[A-Za-z0-9-]{16,80}")) throw new IllegalArgumentException("保存查询的请求标识格式无效");
    long tenant = TenantContext.require();
    String scopedKey = "dataset-question:" + tenant + ":" + user + ":" + key;
    String hash = fingerprint(Arrays.asList(operation, target, request));
    // Serialize writes for the same account across datasets and across app instances.
    var owner = jdbc.queryForList("select id from users where tenant_id=? and id=? and enabled=true for update",
        Long.class, tenant, user);
    if (owner.isEmpty()) throw new AccessDeniedException("账号不可用");
    var previous = records.findByTenantIdAndIdempotencyKey(tenant, scopedKey);
    if (previous.isPresent() && (!operation.equals(previous.get().getOperationKind())
        || !hash.equals(previous.get().getRequestHash())))
      throw new OperationConflictException("请求标识已用于其他查询操作");
    return new Ticket(scopedKey, operation, hash, previous.map(row -> Long.valueOf(row.getOperationId())));
  }

  void complete(Ticket ticket, long question) {
    if (ticket == null) return;
    var record = new IdempotencyRecord();
    record.setTenantId(TenantContext.require());
    record.setIdempotencyKey(ticket.key());
    record.setOperationKind(ticket.operation());
    record.setRequestHash(ticket.hash());
    record.setOperationId(Long.toString(question));
    record.setStatus("SUCCESS");
    records.saveAndFlush(record);
  }

  private String fingerprint(List<?> values) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(values)));
    } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
      throw new IllegalArgumentException("查询配置无法生成请求标识");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  record Ticket(String key, String operation, String hash, Optional<Long> previous) {}
}
