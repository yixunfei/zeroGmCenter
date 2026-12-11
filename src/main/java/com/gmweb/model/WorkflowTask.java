package com.gmweb.model;
import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*; import lombok.*; import java.time.Instant;
@Entity @Table(name="workflow_tasks", indexes=@Index(name="idx_workflow_task_due", columnList="tenant_id,status,next_attempt_at")) @Getter @Setter @NoArgsConstructor
public class WorkflowTask { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; @Column(name="tenant_id",nullable=false) private Long tenantId; @Column(name="instance_id",nullable=false) private Long instanceId; @Column(name="node_key",nullable=false,length=100) private String nodeKey; @Column(name="node_type",nullable=false,length=30) private String nodeType; @Column(nullable=false,length=30) private String status="PENDING"; @Column(nullable=false) private int attemptCount; private Instant nextAttemptAt; private Instant leaseUntil; @Column(length=100) private String workerId; @Column(length=1000) private String lastError; @Column(name="compensation_state",nullable=false,length=30) private String compensationState="NOT_REQUIRED"; @Column(length=4000) private String compensationPayload;
 @Column(name="approvers_json",length=2000) private String approversJson;
 @Column(name="approvals_required",nullable=false) private int approvalsRequired=1;
 @Column(name="approvals_received",nullable=false) private int approvalsReceived;
 @Column(name="decisions_json",length=4000) private String decisionsJson;
 @Column(name="assignee_team_id") private Long assigneeTeamId;
 @Column(name="escalate_after_seconds") private Integer escalateAfterSeconds;
 @Column(name="escalated_at") private Instant escalatedAt;
 @Column(name="escalate_to_role",length=80) private String escalateToRole;
 @Column(name="proxy_for",length=100) private String proxyFor;
 @Column(name="max_execution_seconds") private Integer maxExecutionSeconds;
 @Column(name="started_at") private Instant startedAt;
 @Column(name="finished_at") private Instant finishedAt;
 @JsonIgnore @Column(name="input_json",length=4000) private String inputJson;
 @Column(name="output_json",length=4000) private String outputJson;
 @Column(name="command_task_id") private Long commandTaskId;
 @JsonIgnore @Column(name="command_plan_hash",length=64) private String commandPlanHash;
 @Column(nullable=false) private Instant createdAt=Instant.now(); private Instant updatedAt=Instant.now();
 @JsonGetter("inputJson") public String publicInputs() { return commandPlanHash == null ? inputJson : null; }
}
