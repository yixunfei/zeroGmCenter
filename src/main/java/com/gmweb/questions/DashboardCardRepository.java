package com.gmweb.questions;

import java.util.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface DashboardCardRepository extends JpaRepository<DashboardCard, Long> {
  List<DashboardCard> findByTenantIdAndDashboardIdOrderByPositionAscIdAsc(long tenant, long dashboard);
  Optional<DashboardCard> findByTenantIdAndIdAndDashboardId(long tenant, long id, long dashboard);
  void deleteByTenantIdAndDashboardId(long tenant, long dashboard);
  long countByTenantIdAndQuestionId(long tenant, long question);
  @Query("select count(distinct c.dashboardId) from DashboardCard c where c.tenantId=:tenant and c.questionId=:question")
  long countDashboardsByQuestion(@Param("tenant") long tenant, @Param("question") long question);
}
