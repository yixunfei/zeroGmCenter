package com.gmweb.repo;

import com.gmweb.model.Team;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;

public interface TeamRepository extends JpaRepository<Team, Long> {
  List<Team> findByTenantIdOrderByIdAsc(Long tenantId);
  Optional<Team> findByTenantIdAndId(Long tenantId, Long id);
  Optional<Team> findByTenantIdAndTeamKey(Long tenantId, String teamKey);
}
