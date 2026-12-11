package com.gmweb.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.RedeemCode;
import com.gmweb.model.RedeemCodeBatch;
import com.gmweb.repo.RedeemCodeBatchRepository;
import com.gmweb.repo.RedeemCodeRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RedeemCodeManagementService {
  private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  private final RedeemCodeRepository codes;
  private final RedeemCodeBatchRepository batches;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final SecureRandom random = new SecureRandom();

  public RedeemCodeManagementService(
      RedeemCodeRepository codes, RedeemCodeBatchRepository batches, AuditService audit) {
    this(codes, batches, audit, new ObjectMapper());
  }

  @Autowired
  public RedeemCodeManagementService(
      RedeemCodeRepository codes,
      RedeemCodeBatchRepository batches,
      AuditService audit,
      ObjectMapper mapper) {
    this.codes = codes;
    this.batches = batches;
    this.audit = audit;
    this.mapper = mapper;
  }

  private long tenant() {
    return TenantContext.require();
  }

  public List<RedeemCodeBatch> listBatches(String status) {
    return batches.findByTenantIdOrderByIdDesc(tenant()).stream()
        .filter(b -> status == null || status.isBlank() || status.equalsIgnoreCase(b.getStatus()))
        .sorted(Comparator.comparing(RedeemCodeBatch::getId).reversed())
        .toList();
  }

  public RedeemCodeBatch get(long id) {
    return batches
        .findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Redeem code batch not found"));
  }

  public Map<String, Object> preview(Map<String, Object> b) {
    return preview(b, null);
  }

  public Map<String, Object> preview(Map<String, Object> b, Long environmentId) {
    Normalized n = normalize(b);
    if (environmentId != null) claimLimit(b, n, environmentId);
    return Map.of(
        "codeType",
        n.type,
        "quantity",
        n.quantity,
        "codeLength",
        n.length,
        "checksumEnabled",
        n.checksum,
        "maxUses",
        n.maxUses,
        "approvalRequired",
        n.approval,
        "estimatedRisk",
        n.quantity > 1000 ? "HIGH" : "NORMAL");
  }

  public Map<String, Object> previewImport(Map<String, Object> body) {
    return previewImport(body, null);
  }

  public Map<String, Object> previewImport(Map<String, Object> body, Long environmentId) {
    String csv = Objects.toString(body == null ? null : body.get("csv"), "");
    Map<String, Object> metadata =
        body != null && body.get("metadata") instanceof Map<?, ?> m
            ? mapper.convertValue(m, new TypeReference<Map<String, Object>>() {})
            : Map.of();
    List<String> errors = new ArrayList<>();
    List<String> imported = parseCsv(csv, errors);
    if (environmentId != null && errors.isEmpty() && !imported.isEmpty()) {
      Map<String, Object> scoped = importBatchBody(metadata, imported.size());
      claimLimit(scoped, normalize(scoped), environmentId);
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("valid", errors.isEmpty() && !imported.isEmpty());
    result.put("quantity", imported.size());
    result.put("sampleCodes", imported.stream().limit(5).toList());
    result.put("errors", errors.stream().limit(20).toList());
    result.put(
        "approvalRequired",
        Boolean.parseBoolean(String.valueOf(metadata.getOrDefault("approvalRequired", false))));
    result.put("estimatedRisk", imported.size() > 1000 ? "HIGH" : "NORMAL");
    return result;
  }

  private List<String> parseCsv(String csv, List<String> errors) {
    List<String> values = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    String[] lines = Objects.toString(csv, "").split("\\R", -1);
    int line = 0;
    for (String raw : lines) {
      line++;
      String value = raw.trim();
      if (value.isBlank() || value.startsWith("#")) continue;
      value = value.split(",", 2)[0].trim();
      if (!value.matches("[A-Za-z0-9_-]{4,100}")) {
        errors.add("第" + line + "行兑换码格式无效");
        continue;
      }
      if (!seen.add(value)) {
        errors.add("第" + line + "行兑换码重复");
        continue;
      }
      values.add(value);
    }
    if (values.isEmpty() && !csv.isBlank()) errors.add("CSV 未包含有效兑换码");
    if (values.size() > 10000) errors.add("CSV 最多支持 10000 个兑换码");
    return values;
  }

  @Transactional
  public RedeemCodeBatch create(Map<String, Object> b, String idem, String actor) {
    return create(b, idem, actor, null);
  }

  /** The caller has already authorized issuance for this game environment. */
  @Transactional
  public RedeemCodeBatch create(Map<String, Object> b, String idem, String actor, Long environmentId) {
    if (idem == null || idem.isBlank())
      throw new IllegalArgumentException("Idempotency-Key is required");
    Optional<RedeemCodeBatch> prior = batches.findByTenantIdAndIdempotencyKey(tenant(), idem);
    if (prior.isPresent()) {
      if (!Objects.equals(prior.get().getGameEnvironmentId(), environmentId))
        throw new OperationConflictException("请求标识已用于其他发行范围");
      return prior.get();
    }
    Normalized n = normalize(b);
    if ("IMPORT".equals(n.type))
      throw new IllegalArgumentException("IMPORT batches must use CSV import");
    RedeemCodeBatch batch = makeBatch(n, idem, actor);
    if (environmentId != null) configureClaimScope(batch, b, n, environmentId);
    batch.setStatus(n.approval ? "APPROVAL_PENDING" : "ENABLED");
    batch = batches.save(batch);
    if (!n.approval) generateCodes(batch, n);
    audit.record(
        actor,
        n.approval ? "REDEEM_BATCH_SUBMITTED" : "REDEEM_BATCH_CREATED",
        String.valueOf(batch.getId()),
        "type=" + n.type + ",quantity=" + n.quantity);
    return batch;
  }

  @Transactional
  public RedeemCodeBatch approve(long id, String actor) {
    RedeemCodeBatch batch = lockBatch(id);
    if (!"APPROVAL_PENDING".equals(batch.getStatus()))
      throw new IllegalStateException("Batch is not awaiting approval");
    if (actor.equals(batch.getCreatedBy()))
      throw new IllegalArgumentException("Submitter cannot approve their own batch");
    Normalized n = fromBatch(batch);
    List<String> imported = readImported(batch);
    if (!imported.isEmpty()) {
      for (String code : imported) saveCode(batch, n, code);
    } else generateCodes(batch, n);
    batch.setImportedCodesJson(null);
    batch.setStatus("ENABLED");
    RedeemCodeBatch saved = batches.save(batch);
    audit.record(actor, "REDEEM_BATCH_APPROVED", String.valueOf(id), "codes generated");
    return saved;
  }

  private List<String> readImported(RedeemCodeBatch batch) {
    if (batch.getImportedCodesJson() == null || batch.getImportedCodesJson().isBlank())
      return List.of();
    try {
      return mapper.readValue(batch.getImportedCodesJson(), new TypeReference<List<String>>() {});
    } catch (Exception e) {
      throw new IllegalStateException("Imported code payload is invalid");
    }
  }

  @Transactional
  public RedeemCodeBatch reject(long id, String reason, String actor) {
    RedeemCodeBatch batch = lockBatch(id);
    if (!"APPROVAL_PENDING".equals(batch.getStatus()))
      throw new IllegalStateException("Batch is not awaiting approval");
    batch.setStatus("REJECTED");
    RedeemCodeBatch saved = batches.save(batch);
    audit.record(actor, "REDEEM_BATCH_REJECTED", String.valueOf(id), reason == null ? "" : reason);
    return saved;
  }

  @Transactional
  public RedeemCodeBatch importCsv(
      Map<String, Object> metadata, String csv, String idem, String actor) {
    return importCsv(metadata, csv, idem, actor, null);
  }

  @Transactional
  public RedeemCodeBatch importCsv(
      Map<String, Object> metadata, String csv, String idem, String actor, Long environmentId) {
    if (idem == null || idem.isBlank())
      throw new IllegalArgumentException("Idempotency-Key is required");
    Optional<RedeemCodeBatch> prior = batches.findByTenantIdAndIdempotencyKey(tenant(), idem);
    if (prior.isPresent()) {
      if (!Objects.equals(prior.get().getGameEnvironmentId(), environmentId))
        throw new OperationConflictException("请求标识已用于其他发行范围");
      return prior.get();
    }
    List<String> imported = new ArrayList<>();
    List<String> errors = new ArrayList<>();
    imported = parseCsv(Objects.toString(csv, ""), errors);
    if (!errors.isEmpty()) throw new IllegalArgumentException(String.join("; ", errors));
    if (imported.isEmpty() || imported.size() > 10000)
      throw new IllegalArgumentException("CSV must contain 1-10000 codes");
    Map<String, Object> body = importBatchBody(metadata, imported.size());
    Normalized n = normalize(body);
    RedeemCodeBatch batch = makeBatch(n, idem, actor);
    if (environmentId != null) configureClaimScope(batch, body, n, environmentId);
    batch.setStatus(n.approval ? "APPROVAL_PENDING" : "ENABLED");
    if (n.type.equals("IMPORT")) {
      try {
        batch.setImportedCodesJson(mapper.writeValueAsString(imported));
      } catch (Exception e) {
        throw new IllegalArgumentException("Unable to store imported codes");
      }
    }
    batch = batches.save(batch);
    if (!n.approval) {
      for (String code : imported) saveCode(batch, n, code);
      batch.setImportedCodesJson(null);
      batches.save(batch);
    }
    audit.record(
        actor,
        "REDEEM_BATCH_IMPORTED",
        String.valueOf(batch.getId()),
        "quantity=" + imported.size());
    return batch;
  }

  private static Map<String, Object> importBatchBody(Map<String, Object> metadata, int quantity) {
    Map<String, Object> body = new LinkedHashMap<>(metadata == null ? Map.of() : metadata);
    body.put("codeType", "IMPORT");
    body.put("quantity", quantity);
    return body;
  }

  @Transactional
  public RedeemCodeBatch invalidate(long id, String reason, String actor) {
    RedeemCodeBatch batch = lockBatch(id);
    Instant now = Instant.now();
    batch.setStatus("INVALIDATED");
    batch.setInvalidatedAt(now);
    for (RedeemCode code : codes.findByTenantIdAndBatchId(tenant(), id)) {
      code.setStatus("INVALIDATED");
      code.setInvalidatedAt(now);
      codes.save(code);
    }
    RedeemCodeBatch saved = batches.save(batch);
    audit.record(
        actor, "REDEEM_BATCH_INVALIDATED", String.valueOf(id), Objects.toString(reason, ""));
    return saved;
  }

  @Transactional
  public RedeemCodeBatch extend(long id, Instant expires, String actor) {
    RedeemCodeBatch batch = lockBatch(id);
    if (!"ENABLED".equals(batch.getStatus()) || batch.getInvalidatedAt() != null)
      throw new IllegalStateException("Only enabled batches can be extended");
    if (expires == null
        || !expires.isAfter(Instant.now())
        || batch.getExpiresAt() == null
        || !expires.isAfter(batch.getExpiresAt()))
      throw new IllegalArgumentException(
          "expiresAt must extend the current expiry into the future");
    batch.setExtendedFrom(batch.getExpiresAt());
    batch.setExpiresAt(expires);
    for (RedeemCode code : codes.findByTenantIdAndBatchId(tenant(), id)) {
      code.setExpiresAt(expires);
      codes.save(code);
    }
    audit.record(actor, "REDEEM_BATCH_EXTENDED", String.valueOf(id), "expiresAt=" + expires);
    return batches.save(batch);
  }

  public Map<String, Object> stats(long id) {
    RedeemCodeBatch batch = get(id);
    List<RedeemCode> all = codes.findByTenantIdAndBatchId(tenant(), id);
    Instant now = Instant.now();
    long available =
        "ENABLED".equals(batch.getStatus()) && batch.getInvalidatedAt() == null
            ? all.stream().filter(code -> usable(code, now)).count()
            : 0;
    return Map.of(
        "batchId",
        id,
        "quantity",
        all.size(),
        "usedCount",
        all.stream().mapToLong(RedeemCode::getUsedCount).sum(),
        "reservedCount",
        all.stream().mapToLong(RedeemCode::getReservedCount).sum(),
        "available",
        available,
        "status",
        batch.getStatus());
  }

  public List<RedeemCode> codesForBatch(long id) {
    return codes.findByTenantIdAndBatchId(tenant(), id);
  }

  public void validateRedemption(
      String code, String channel, String zone, String platform, Instant now) {
    RedeemCode value =
        codes
            .findByTenantIdAndCode(tenant(), code)
            .orElseThrow(() -> new IllegalArgumentException("Code not found"));
    if (value.getBatchId() != null) {
      RedeemCodeBatch batch = get(value.getBatchId());
      if (!"ENABLED".equals(batch.getStatus()) || batch.getInvalidatedAt() != null)
        throw new IllegalStateException("Code batch is not enabled");
    }
    if (!usable(value, now))
      throw new IllegalStateException("Code is inactive, expired or exhausted");
    if (!allowed(value.getChannels(), channel)
        || !allowed(value.getZoneIds(), zone)
        || !allowed(value.getPlatforms(), platform))
      throw new IllegalStateException("Code is not available for this scope");
  }

  static boolean usable(RedeemCode code, Instant now) {
    return "ENABLED".equals(code.getStatus())
        && code.getInvalidatedAt() == null
        && (code.getStartsAt() == null || !now.isBefore(code.getStartsAt()))
        && (code.getExpiresAt() == null || now.isBefore(code.getExpiresAt()))
        && (long) code.getUsedCount() + code.getReservedCount() < code.getMaxUses();
  }

  static boolean allowed(String csv, String value) {
    return csv == null
        || csv.isBlank()
        || Arrays.stream(csv.split(",")).map(String::trim).anyMatch(x -> x.equalsIgnoreCase(value));
  }

  private RedeemCodeBatch makeBatch(Normalized n, String idem, String actor) {
    RedeemCodeBatch b = new RedeemCodeBatch();
    b.setTenantId(tenant());
    b.setName(n.name);
    b.setQuantity(n.quantity);
    b.setRewardJson(n.reward);
    b.setIdempotencyKey(idem);
    b.setCodeType(n.type);
    b.setFixedCode(n.fixed);
    b.setCodePrefix(n.prefix);
    b.setChecksumEnabled(n.checksum);
    b.setCodeLength(n.length);
    b.setMaxUses(n.maxUses);
    b.setStartsAt(n.starts);
    b.setExpiresAt(n.expires);
    b.setChannels(n.channels);
    b.setZoneIds(n.zones);
    b.setPlatforms(n.platforms);
    b.setRewardPackageKey(n.rewardPackage);
    b.setRewardVersion(n.rewardVersion);
    b.setApprovalRequired(n.approval);
    b.setCreatedBy(actor);
    return b;
  }

  private RedeemCodeBatch lockBatch(long id) {
    return batches.lockBatch(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Redeem code batch not found"));
  }

  private static void configureClaimScope(RedeemCodeBatch batch, Map<String, Object> body, Normalized n, long environmentId) {
    batch.setMaxUsesPerPlayer(claimLimit(body, n, environmentId));
    batch.setGameEnvironmentId(environmentId);
  }

  private static int claimLimit(Map<String, Object> body, Normalized n, long environmentId) {
    if (environmentId <= 0 || !n.approval || n.rewardPackage.isBlank() || n.rewardPackage.length() > 160
        || n.rewardVersion.isBlank() || n.rewardVersion.length() > 60)
      throw new IllegalArgumentException("兑付批次需要游戏环境、奖励包版本及独立审批");
    int maxUsesPerPlayer = Integer.parseInt(Objects.toString(body.getOrDefault("maxUsesPerPlayer", 1)));
    if (maxUsesPerPlayer < 1 || maxUsesPerPlayer > n.maxUses)
      throw new IllegalArgumentException("玩家领取上限必须在 1 到每码使用上限之间");
    return maxUsesPerPlayer;
  }

  private void generateCodes(RedeemCodeBatch batch, Normalized n) {
    for (int i = 0; i < n.quantity; i++)
      saveCode(
          batch,
          n,
          "IMPORT".equals(n.type)
              ? generate(n.prefix, n.length, n.checksum)
              : n.type.equals("FIXED") ? n.fixed : generate(n.prefix, n.length, n.checksum));
  }

  private void saveCode(RedeemCodeBatch batch, Normalized n, String value) {
    RedeemCode c = new RedeemCode();
    c.setTenantId(tenant());
    c.setBatchId(batch.getId());
    c.setBatchName(batch.getName());
    c.setCode(value);
    c.setReward(n.reward);
    c.setMaxUses(n.maxUses);
    c.setStartsAt(n.starts);
    c.setExpiresAt(n.expires);
    c.setChannels(n.channels);
    c.setZoneIds(n.zones);
    c.setPlatforms(n.platforms);
    codes.save(c);
  }

  private Normalized fromBatch(RedeemCodeBatch b) {
    return new Normalized(
        b.getCodeType(),
        b.getName(),
        b.getQuantity(),
        b.getCodeLength(),
        b.isChecksumEnabled(),
        b.getMaxUses(),
        b.getStartsAt(),
        b.getExpiresAt(),
        b.getFixedCode(),
        b.getCodePrefix(),
        b.getRewardJson(),
        b.getChannels(),
        b.getZoneIds(),
        b.getPlatforms(),
        b.getRewardPackageKey(),
        b.getRewardVersion(),
        false);
  }

  private String generate(String prefix, int length, boolean checksum) {
    StringBuilder s = new StringBuilder(prefix == null ? "" : prefix);
    while (s.length() < length) s.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
    if (s.length() > length) s.setLength(length);
    if (checksum) s.append(checksum(s.toString()));
    return s.toString();
  }

  private char checksum(String value) {
    int sum = 0;
    for (char c : value.toCharArray()) sum += c;
    return ALPHABET.charAt(sum % ALPHABET.length());
  }

  private Normalized normalize(Map<String, Object> b) {
    String type =
        Objects.toString(b.getOrDefault("codeType", "RANDOM"), "RANDOM").toUpperCase(Locale.ROOT);
    if (!Set.of("FIXED", "RANDOM", "IMPORT").contains(type))
      throw new IllegalArgumentException("codeType is invalid");
    int quantity = Integer.parseInt(String.valueOf(b.getOrDefault("quantity", 1)));
    if (quantity < 1 || quantity > 10000)
      throw new IllegalArgumentException("quantity is out of range");
    int length = Integer.parseInt(String.valueOf(b.getOrDefault("codeLength", 16)));
    if (length < 6 || length > 64) throw new IllegalArgumentException("codeLength is out of range");
    int max = Integer.parseInt(String.valueOf(b.getOrDefault("maxUses", 1)));
    if (max < 1 || max > 1000000) throw new IllegalArgumentException("maxUses is out of range");
    Instant starts = parse(b.get("startsAt")), expires = parse(b.get("expiresAt"));
    if (expires != null
        && (starts != null ? !expires.isAfter(starts) : !expires.isAfter(Instant.now())))
      throw new IllegalArgumentException("expiresAt is invalid");
    String fixed = Objects.toString(b.getOrDefault("fixedCode", ""), "");
    if ("FIXED".equals(type) && (fixed.isBlank() || !fixed.matches("[A-Za-z0-9_-]{4,100}")))
      throw new IllegalArgumentException("fixedCode is invalid");
    String prefix = Objects.toString(b.getOrDefault("codePrefix", ""), "");
    if (prefix.length() > 40) throw new IllegalArgumentException("codePrefix is too long");
    if (!prefix.matches("[A-Za-z0-9_-]*"))
      throw new IllegalArgumentException("codePrefix is invalid");
    if ("RANDOM".equals(type) && prefix.length() > length - 4)
      throw new IllegalArgumentException("codePrefix must leave at least four random characters");
    if ("FIXED".equals(type)) quantity = 1;
    return new Normalized(
        type,
        Objects.toString(b.getOrDefault("batchName", "batch")),
        quantity,
        length,
        Boolean.parseBoolean(String.valueOf(b.getOrDefault("checksumEnabled", false))),
        max,
        starts,
        expires,
        fixed,
        prefix,
        Objects.toString(b.getOrDefault("reward", "")),
        Objects.toString(b.getOrDefault("channels", "")),
        Objects.toString(b.getOrDefault("zoneIds", "")),
        Objects.toString(b.getOrDefault("platforms", "")),
        Objects.toString(b.getOrDefault("rewardPackageKey", "")),
        Objects.toString(b.getOrDefault("rewardVersion", "")),
        Boolean.parseBoolean(String.valueOf(b.getOrDefault("approvalRequired", false))));
  }

  private Instant parse(Object v) {
    if (v == null || String.valueOf(v).isBlank()) return null;
    return Instant.parse(String.valueOf(v));
  }

  private record Normalized(
      String type,
      String name,
      int quantity,
      int length,
      boolean checksum,
      int maxUses,
      Instant starts,
      Instant expires,
      String fixed,
      String prefix,
      String reward,
      String channels,
      String zones,
      String platforms,
      String rewardPackage,
      String rewardVersion,
      boolean approval) {}
}
