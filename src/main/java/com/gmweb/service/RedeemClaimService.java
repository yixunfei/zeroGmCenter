package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.RedeemClaim;
import com.gmweb.model.RedeemCodeBatch;
import com.gmweb.repo.RedeemClaimRepository;
import com.gmweb.repo.RedeemCodeBatchRepository;
import com.gmweb.repo.RedeemCodeRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Reserves a code use and persists the corresponding reward request in one transaction. */
@Service
public class RedeemClaimService {
  private final RedeemCodeRepository codes;
  private final RedeemCodeBatchRepository batches;
  private final RedeemClaimRepository claims;
  private final ScopeContextService scopes;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final TransactionTemplate reservations;

  public RedeemClaimService(RedeemCodeRepository codes, RedeemCodeBatchRepository batches,
      RedeemClaimRepository claims, ScopeContextService scopes, AuditService audit, ObjectMapper mapper,
      PlatformTransactionManager transactions) {
    this.codes = codes;
    this.batches = batches;
    this.claims = claims;
    this.scopes = scopes;
    this.audit = audit;
    this.mapper = mapper;
    this.reservations = new TransactionTemplate(transactions);
    reservations.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    reservations.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** Callers obtain this identity from the configured game adapter after authenticating a player. */
  public record GameIdentity(long gameId, long environmentId, String playerRef, Long zoneId, String channel, String platform) {}

  public record Reservation(long claimId, String status) {}

  public Reservation reserve(GameIdentity player, String presentedCode, String idempotencyKey) {
    long tenant = TenantContext.require();
    validateIdentity(tenant, player);
    if (presentedCode == null || !presentedCode.matches("[A-Za-z0-9_-]{4,100}")
        || idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9._:-]{1,160}"))
      throw new IllegalArgumentException("兑换码或请求标识无效");

    String keyHash = digest(idempotencyKey.getBytes(StandardCharsets.UTF_8));
    String requestHash = fingerprint(player, presentedCode);
    try {
      return reservations.execute(tx -> reserve(tenant, player, presentedCode, keyHash, requestHash));
    } catch (DataIntegrityViolationException failure) {
      // Requests for different codes can reach the same unique key under different row locks.
      RedeemClaim prior = prior(tenant, player, keyHash);
      if (prior != null) return replay(prior, requestHash);
      throw failure;
    }
  }

  private Reservation reserve(long tenant, GameIdentity player, String presentedCode, String keyHash, String requestHash) {
    RedeemClaim prior = prior(tenant, player, keyHash);
    if (prior != null) return replay(prior, requestHash);

    // Batch before code is the same order used by invalidation and extension.
    var location = codes.locate(tenant, presentedCode).orElseThrow(RedeemClaimService::unavailable);
    if (location.getBatchId() == null) throw unavailable();
    var batch = batches.lockBatch(tenant, location.getBatchId()).orElseThrow(RedeemClaimService::unavailable);
    var code = codes.lockCode(tenant, location.getId(), batch.getId()).orElseThrow(RedeemClaimService::unavailable);
    prior = prior(tenant, player, keyHash);
    if (prior != null) return replay(prior, requestHash);
    Instant now = Instant.now();
    if (!eligibleBatch(batch, player, now) || !presentedCode.equals(code.getCode()) || code.isRedeemed()
        || !RedeemCodeManagementService.usable(code, now)
        || !RedeemCodeManagementService.allowed(code.getChannels(), player.channel())
        || !RedeemCodeManagementService.allowed(code.getZoneIds(), Objects.toString(player.zoneId(), ""))
        || !RedeemCodeManagementService.allowed(code.getPlatforms(), player.platform())) throw unavailable();

    String playerKey = digest(player.playerRef().getBytes(StandardCharsets.UTF_8));
    long priorUses = claims.countByTenantIdAndCodeIdAndPlayerKeyAndStatusNot(tenant, code.getId(), playerKey, RedeemClaim.REJECTED);
    if (priorUses >= batch.getMaxUsesPerPlayer())
      throw new OperationConflictException("该玩家已达到此兑换码的领取上限");

    code.setReservedCount(code.getReservedCount() + 1);
    RedeemClaim claim = new RedeemClaim();
    claim.setTenantId(tenant);
    claim.setGameId(player.gameId());
    claim.setEnvironmentId(player.environmentId());
    claim.setBatchId(batch.getId());
    claim.setCodeId(code.getId());
    claim.setPlayerRef(player.playerRef());
    claim.setPlayerKey(playerKey);
    claim.setRequestKeyHash(keyHash);
    claim.setRequestHash(requestHash);
    claim.setRewardKey(batch.getRewardPackageKey());
    claim.setRewardVersion(batch.getRewardVersion());
    claim.setCreatedAt(now);
    claims.saveAndFlush(claim);
    audit.record("game:" + player.gameId(), "REDEEM_CLAIM_RESERVED", String.valueOf(claim.getId()),
        "batchId=" + batch.getId() + ",codeId=" + code.getId() + ",environmentId=" + player.environmentId());
    return new Reservation(claim.getId(), claim.getStatus());
  }

  private void validateIdentity(long tenant, GameIdentity player) {
    if (player == null || player.playerRef() == null || player.playerRef().isBlank() || player.playerRef().length() > 128
        || player.playerRef().chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("游戏没有返回有效玩家身份");
    var environment = scopes.requireEnvironment(player.environmentId());
    if (!Objects.equals(environment.getGameId(), player.gameId()) || !environment.isEnabled()
        || !"ACTIVE".equals(environment.getStatus()) || !scopes.requireGame(player.gameId()).isEnabled()
        || !scopes.loadTenant(tenant).acceptsWrites()) throw unavailable();
    if (player.zoneId() != null) {
      var zone = scopes.resolveZone(tenant, player.zoneId().toString());
      if (zone == null || !zone.isEnabled() || !Objects.equals(zone.getGameId(), player.gameId())
          || !Objects.equals(zone.getEnvironmentId(), player.environmentId())) throw unavailable();
    }
  }

  private RedeemClaim prior(long tenant, GameIdentity player, String keyHash) {
    return claims.findByTenantIdAndEnvironmentIdAndRequestKeyHash(tenant, player.environmentId(), keyHash).orElse(null);
  }

  private static Reservation replay(RedeemClaim prior, String requestHash) {
    if (!prior.getRequestHash().equals(requestHash)) throw new OperationConflictException("兑换请求标识已用于其他申请");
    return new Reservation(prior.getId(), prior.getStatus());
  }

  private static boolean eligibleBatch(RedeemCodeBatch batch, GameIdentity player, Instant now) {
    return Objects.equals(batch.getGameEnvironmentId(), player.environmentId())
        && "ENABLED".equals(batch.getStatus()) && batch.getInvalidatedAt() == null
        && (batch.getStartsAt() == null || !now.isBefore(batch.getStartsAt()))
        && (batch.getExpiresAt() == null || now.isBefore(batch.getExpiresAt()))
        && batch.getRewardPackageKey() != null && !batch.getRewardPackageKey().isBlank()
        && batch.getRewardVersion() != null && !batch.getRewardVersion().isBlank();
  }

  private String fingerprint(GameIdentity player, String code) {
    try {
      return digest(mapper.writeValueAsBytes(Arrays.asList(player.gameId(), player.environmentId(), player.playerRef(),
          player.zoneId(), player.channel(), player.platform(), code)));
    } catch (JsonProcessingException invalid) {
      throw new IllegalArgumentException("兑换请求参数无效");
    }
  }

  private static String digest(byte[] input) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static OperationConflictException unavailable() {
    return new OperationConflictException("兑换码不可用于当前范围或额度已用完");
  }
}
