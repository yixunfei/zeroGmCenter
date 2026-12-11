package com.gmweb.questions;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity @Table(name = "dataset_question_visualizations") @Getter @Setter @NoArgsConstructor
public class QuestionVisualization {
  /** The question-level shared contribution; positive ids are personal preferences of that user. */
  public static final long SHARED_OWNER = 0L;
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long questionId;
  private long userId;
  @Column(length = 8) private String view;
  @Column(length = 100) private String groupField;
  @Column(length = 100) private String metricField;
  private long updatedBy;
  private Instant updatedAt = Instant.now();
}
