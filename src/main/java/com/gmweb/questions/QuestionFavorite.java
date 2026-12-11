package com.gmweb.questions;

import jakarta.persistence.*;
import lombok.*;

@Entity @Table(name = "dataset_question_favorites") @Getter @Setter @NoArgsConstructor
public class QuestionFavorite {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private long tenantId;
  private long questionId;
  private long userId;
}
