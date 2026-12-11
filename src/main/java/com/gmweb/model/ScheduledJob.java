package com.gmweb.model;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "scheduled_jobs", uniqueConstraints = @UniqueConstraint(name = "uq_scheduled_job_key", columnNames = {"tenant_id", "job_key"}))
@Getter @Setter @NoArgsConstructor
public class ScheduledJob {
  public static final String ACTIVE = "ACTIVE";
  public static final String DISABLED = "DISABLED";
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  @Column(name = "tenant_id", nullable = false) private Long tenantId;
  @Column(name = "job_key", nullable = false, length = 160) private String jobKey;
  @Column(nullable = false, length = 160) private String name;
  @Column(name = "task_type", nullable = false, length = 30) private String taskType;
  @Column(name = "target_ref", nullable = false, length = 200) private String targetRef;
  @Column(name = "cron_expression", nullable = false, length = 120) private String cronExpression;
  @Column(nullable = false, length = 80) private String timezone = "UTC";
  @Column(nullable = false) private boolean enabled = true;
  @Column(name = "max_retries", nullable = false) private int maxRetries = 3;
  @Column(name = "notify_on_failure", nullable = false) private boolean notifyOnFailure;
  @Column(name = "approval_required", nullable = false) private boolean approvalRequired;
  @Column(nullable = false) private boolean idempotent = true;
  @Column(name = "game_id") private Long gameId;
  @Column(name = "environment_id") private Long environmentId;
  @Column(nullable = false, length = 30) private String status = ACTIVE;
  @Column(name = "next_run_at") private Instant nextRunAt;
  @Column(name = "last_run_at") private Instant lastRunAt;
  @Column(name = "created_by", length = 100) private String createdBy;
  @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();
  @Column(name = "updated_at", nullable = false) private Instant updatedAt = Instant.now();
  @Version @Column(nullable = false) private long version;
}
