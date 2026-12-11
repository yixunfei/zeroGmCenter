package com.gmweb.repo;

import com.gmweb.model.Player;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PlayerRepository extends JpaRepository<Player, Long> {
  List<Player> findByTenantId(Long tenantId);
  Page<Player> findByTenantId(Long tenantId, Pageable pageable);
  Optional<Player> findByTenantIdAndId(Long tenantId, Long id);
  Optional<Player> findByTenantIdAndAccountId(Long tenantId, String accountId);

  @Query("""
      select player from Player player where player.tenantId = :tenant
        and ((:playerId is not null and player.id = :playerId)
          or (:account = true and player.accountId = :term)
          or (:nickname = true and lower(player.nickname) like :pattern escape '!'))
      """)
  Page<Player> search(@Param("tenant") long tenant, @Param("playerId") Long playerId, @Param("term") String term,
      @Param("pattern") String pattern, @Param("account") boolean account, @Param("nickname") boolean nickname, Pageable page);
}
