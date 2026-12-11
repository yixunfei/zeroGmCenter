package com.gmweb.repo;
import com.gmweb.model.PlayerEvent;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PlayerEventRepository extends JpaRepository<PlayerEvent,Long> {
  List<PlayerEvent> findByTenantIdAndEventTimeBetween(Long tenantId, LocalDateTime from, LocalDateTime to);
  Slice<HistoryRow> findByTenantIdAndPlayerIdOrderByEventTimeDescIdDesc(Long tenantId, String playerId, Pageable page);

  record HistoryRow(String eventName, LocalDateTime eventTime, String channel, String region) {}
}
