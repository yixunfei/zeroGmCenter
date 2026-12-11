package com.gmweb.routing;

import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DatasetGrantRepository extends JpaRepository<DatasetGrant, Long> {
  List<DatasetGrant> findByTenantIdAndDatasetId(long tenant, long dataset);
  Optional<DatasetGrant> findByTenantIdAndId(long tenant, long id);

  @Query("""
      select d.gameId as gameId, a.subjectType as subjectType, a.subject as subject, a.scopeJson as scopeJson
      from DatasetGrant a, Dataset d
      where a.tenantId=:tenant and d.tenantId=:tenant and d.id=a.datasetId
        and (:game is null or d.gameId=:game)
        and ((a.subjectType='USER' and a.subject=:username) or (a.subjectType='ROLE' and a.subject=:role)
          or (a.subjectType='TEAM' and a.subject in :teams))
      """)
  List<WorkspaceGrant> workspaceCandidates(@Param("tenant") long tenant, @Param("game") Long game,
      @Param("username") String username, @Param("role") String role, @Param("teams") Collection<String> teams);

  interface WorkspaceGrant {
    long getGameId();
    String getSubjectType();
    String getSubject();
    String getScopeJson();
  }
}
