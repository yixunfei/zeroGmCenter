package com.gmweb.questions;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface QuestionVisualizationRepository extends JpaRepository<QuestionVisualization, Long> {
  Optional<QuestionVisualization> findByTenantIdAndQuestionIdAndUserId(long tenant, long question, long user);
}
