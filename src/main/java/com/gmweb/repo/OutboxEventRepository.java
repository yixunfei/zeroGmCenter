package com.gmweb.repo;
import com.gmweb.model.OutboxEvent; import org.springframework.data.jpa.repository.*; import org.springframework.data.repository.query.Param; import java.time.Instant; import java.util.*;
public interface OutboxEventRepository extends JpaRepository<OutboxEvent,Long>{
  Optional<OutboxEvent> findByTenantIdAndIdempotencyKey(Long tenantId,String key);
  List<OutboxEvent> findByTenantIdOrderByCreatedAtDesc(Long tenantId);
  @Query("select o.id from OutboxEvent o where o.status in ('PENDING','RETRY_WAIT','CLAIMED') and (o.nextAttemptAt is null or o.nextAttemptAt <= :now) and (o.leaseUntil is null or o.leaseUntil <= :now) order by o.id")
  List<Long> findDueIds(@Param("now") Instant now);
  List<OutboxEvent> findByStatusIn(Collection<String> statuses);

  @Query("select o.id from OutboxEvent o where o.status in ('PENDING','RETRY_WAIT','CLAIMED') order by o.id")
  List<Long> findDispatchableIds();

  @Query("select o.id from OutboxEvent o where o.status='CLAIMED' order by o.id")
  List<Long> findClaimedIds();
  @Modifying @Query("update OutboxEvent o set o.status='CLAIMED', o.workerId=:worker, o.leaseUntil=:lease where o.id=:id and (o.status in ('PENDING','RETRY_WAIT') or (o.status='CLAIMED' and (o.workerId=:worker or o.leaseUntil <= :now)))")
  int claim(@Param("id") Long id,@Param("worker") String worker,@Param("lease") Instant lease,@Param("now") Instant now);
}
