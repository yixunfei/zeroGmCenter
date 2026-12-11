package com.gmweb.repo;

import com.gmweb.model.Game;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;

public interface GameRepository extends JpaRepository<Game, Long> {
  List<Game> findByTenantIdOrderByIdAsc(Long tenantId);
  List<Game> findByTenantIdAndEnabledTrueAndIdInOrderByNameAscIdAsc(Long tenantId, Collection<Long> ids);
  Optional<Game> findByTenantIdAndId(Long tenantId, Long id);
  Optional<Game> findByTenantIdAndGameKey(Long tenantId, String gameKey);
  long countByTenantId(Long tenantId);
}
