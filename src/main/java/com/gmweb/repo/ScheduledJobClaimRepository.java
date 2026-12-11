package com.gmweb.repo;

import com.gmweb.model.ScheduledJobClaim;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ScheduledJobClaimRepository extends JpaRepository<ScheduledJobClaim, Long> {
  Optional<ScheduledJobClaim> findByTenantIdAndIdempotencyKey(Long tenantId, String idempotencyKey);

  @Query("select c from ScheduledJobClaim c where c.state = 'CLAIMED' and c.runId is null and c.claimedAt < :before")
  List<ScheduledJobClaim> findUnlinkedBeyondGrace(@Param("before") Instant before);

  @Query("select c from ScheduledJobClaim c where c.jobId = :jobId and c.state = 'CLAIMED' and c.runId is null")
  List<ScheduledJobClaim> findOpenClaims(@Param("jobId") Long jobId);

  // C2/T8a ledger link CAS: a late C2 of the original thread must lose and roll back its run.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobClaim c set c.state = 'RUN_LINKED', c.runId = :runId "
      + "where c.id = :claimId and c.state = 'CLAIMED' and c.runId is null")
  int linkRun(@Param("claimId") Long claimId, @Param("runId") Long runId);

  // T8b: business-impossible claims are marked MISSED by CAS; losers do not emit the event.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobClaim c set c.state = 'MISSED' "
      + "where c.id = :claimId and c.state = 'CLAIMED' and c.runId is null")
  int markMissed(@Param("claimId") Long claimId);

  // Repair path of T8a unique conflicts: backfill the existing run reference.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobClaim c set c.state = 'RUN_LINKED', c.runId = :runId "
      + "where c.id = :claimId and c.runId is null")
  int repairLink(@Param("claimId") Long claimId, @Param("runId") Long runId);
}
