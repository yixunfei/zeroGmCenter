package com.gmweb.questions;

import jakarta.persistence.LockModeType;
import java.util.*;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface DashboardRepository extends JpaRepository<Dashboard, Long> {
  Optional<Dashboard> findByTenantIdAndId(long tenant, long id);
  /**
   * Directory authorization pushed into the query, mirroring QuestionAccess.requireVisible:
   * owner, platform administrator, PROJECT, or an active member of an enabled same-game TEAM.
   * Filtering before paging means {@code hasMore} and page contents only ever describe readable
   * boards; there is no post-page scan whose budget could leak existence through either channel.
   */
  @Query("""
      select d from Dashboard d
      where d.tenantId = :tenant and d.gameId = :game
        and lower(d.name) like lower(concat('%', :search, '%'))
      """ + QuestionAccess.DIRECTORY_SHARING + """
      order by d.updatedAt desc, d.id desc""")
  Slice<Dashboard> findVisibleByGame(@Param("tenant") long tenant, @Param("game") long game, @Param("search") String search,
      @Param("userId") long userId, @Param("administrator") boolean administrator, Pageable page);
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select d from Dashboard d where d.tenantId=:tenant and d.id=:id")
  Optional<Dashboard> lock(@Param("tenant") long tenant, @Param("id") long id);
}
