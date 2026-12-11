package com.gmweb.repo;
import com.gmweb.model.*; import org.springframework.data.jpa.repository.*; import java.time.LocalDateTime; import java.util.*;
public interface FunnelEventRepository extends JpaRepository<FunnelEvent,Long> { List<FunnelEvent> findByTenantIdAndEventTimeBetween(Long tenantId, LocalDateTime from, LocalDateTime to); }
