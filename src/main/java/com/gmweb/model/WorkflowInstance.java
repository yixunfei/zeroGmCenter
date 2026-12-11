package com.gmweb.model;
import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*; import lombok.*; import java.time.Instant;
@Entity @Table(name="workflow_instances", uniqueConstraints=@UniqueConstraint(name="uq_workflow_instance_idem", columnNames={"tenant_id","idempotency_key"})) @Getter @Setter @NoArgsConstructor
public class WorkflowInstance { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; @Column(name="tenant_id",nullable=false) private Long tenantId; @Column(name="definition_id",nullable=false) private Long definitionId; @Column(name="business_type",nullable=false,length=80) private String businessType; @Column(name="business_key",length=180) private String businessKey; @Column(nullable=false,length=30) private String status="PENDING"; @Column(name="failure_class",length=30) private String failureClass; @Column(name="last_error",length=2000) private String lastError; @Column(length=2000) private String result; @Column(name="idempotency_key",nullable=false,length=180) private String idempotencyKey; @Column(length=100) private String actor; @Column(length=100) private String traceId; @Column(name="current_node",length=100) private String currentNode;
 @Column(name="definition_version",nullable=false) private int definitionVersion=1;
 @Column(name="definition_hash",length=64) private String definitionHash;
 @Column(name="request_hash",length=64) private String requestHash;
 @Column(name="game_id") private Long gameId;
 @Column(name="environment_id") private Long environmentId;
 @Column(name="zone_id") private Long zoneId;
 @Column(name="runtime_mode",nullable=false,length=16) private String runtimeMode="LEGACY";
 @JsonIgnore @Column(name="command_requester_id") private Long commandRequesterId;
 @JsonIgnore @Column(name="variables_json",length=8000) private String variablesJson;
 @Column(name="deadline_at") private Instant deadlineAt;
 @Column(nullable=false) private Instant createdAt=Instant.now(); private Instant updatedAt=Instant.now();
 @JsonGetter("variablesJson") public String publicVariables() { return "GRAPH".equals(runtimeMode) ? null : variablesJson; }
}
