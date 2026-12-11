package com.gmweb.repo;

import com.gmweb.model.TeamMember;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;

public interface TeamMemberRepository extends JpaRepository<TeamMember, Long> {
  List<TeamMember> findByTenantIdAndTeamId(Long tenantId, Long teamId);
  List<TeamMember> findByTenantIdAndUserIdAndEnabledTrue(Long tenantId, Long userId);
  Optional<TeamMember> findByTenantIdAndTeamIdAndUserId(Long tenantId, Long teamId, Long userId);
  void deleteByTenantIdAndTeamId(Long tenantId, Long teamId);
}
