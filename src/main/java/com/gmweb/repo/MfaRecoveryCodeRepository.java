package com.gmweb.repo;

import com.gmweb.model.MfaRecoveryCode;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface MfaRecoveryCodeRepository extends JpaRepository<MfaRecoveryCode, Long> {
  Optional<MfaRecoveryCode> findByTenantIdAndUserIdAndCodeHashAndConsumedAtIsNullAndRevokedAtIsNull(long tenant, long user, String hash);
  long countByTenantIdAndUserIdAndConsumedAtIsNullAndRevokedAtIsNull(long tenant, long user);

  @Modifying
  @Query("update MfaRecoveryCode c set c.revokedAt = :now where c.tenantId = :tenant and c.userId = :user and c.consumedAt is null and c.revokedAt is null")
  int revokeUnused(@Param("tenant") long tenant, @Param("user") long user, @Param("now") Instant now);
}
