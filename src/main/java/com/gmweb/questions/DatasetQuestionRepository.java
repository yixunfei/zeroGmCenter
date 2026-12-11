package com.gmweb.questions;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.List;
import java.time.Instant;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface DatasetQuestionRepository extends JpaRepository<DatasetQuestion, Long> {
  Optional<DatasetQuestion> findByTenantIdAndId(long tenant, long id);
  @Query("select q.datasetId from DatasetQuestion q where q.tenantId=:tenant and q.id=:id")
  Optional<Long> sourceDataset(long tenant, long id);
  boolean existsByTenantIdAndDatasetId(long tenant, long dataset);
  @Query("""
      select d from DatasetQuestion d where d.tenantId=:tenant and d.gameId=:game
        and lower(d.name) like lower(:search) escape '!'
        and (:visibility is null or d.visibility = :visibility)
        and (:favoriteOnly=false or exists(select f.id from QuestionFavorite f
             where f.tenantId=:tenant and f.questionId=d.id and f.userId=:userId))
        and (:beforeTime is null or d.updatedAt < :beforeTime or (d.updatedAt = :beforeTime and d.id < :beforeId))
      """ + QuestionAccess.DIRECTORY_SHARING + " order by d.updatedAt desc,d.id desc")
  List<DatasetQuestion> catalog(long tenant, long game, String search, String visibility, boolean favoriteOnly, long userId,
      boolean administrator, Instant beforeTime, Long beforeId, Pageable limit);
  @Query("select distinct d.gameId from DatasetQuestion d where d.tenantId=:tenant " + QuestionAccess.DIRECTORY_SHARING)
  List<Long> visibleGames(long tenant, long userId, boolean administrator);
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select q from DatasetQuestion q where q.tenantId=:tenant and q.id=:id")
  Optional<DatasetQuestion> lock(@Param("tenant") long tenant, @Param("id") long id);
}
