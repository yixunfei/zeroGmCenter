package com.gmweb.questions;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface QuestionFavoriteRepository extends JpaRepository<QuestionFavorite, Long> {
  Optional<QuestionFavorite> findByTenantIdAndQuestionIdAndUserId(long tenant, long question, long user);
}
