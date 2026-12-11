package com.gmweb.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcType;

/**
 * Persisted schema-v1 facts for one legacy export artifact.
 *
 * <p>One row per {@code (tenant_id, export_job_id)}; the unique constraint is the database-level
 * guard against a second completion of the same job. The canonical payload is the only business
 * fact carrier: the sibling columns exist for lookup, integrity and time ordering, not as a second
 * copy of columns, rules, scope or digests. The row is inserted once and never updated.
 */
@Entity
@Table(
    name = "legacy_export_artifact_facts",
    uniqueConstraints =
        @UniqueConstraint(
            name = "uq_legacy_artifact_facts_job",
            columnNames = {"tenant_id", "export_job_id"}))
@Getter
@Setter
@NoArgsConstructor
public class LegacyExportArtifactFact {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;

  @Column(name = "export_job_id", nullable = false)
  private Long exportJobId;

  @Column(name = "schema_version", nullable = false)
  private int schemaVersion;

  /** Canonical UTF-8 JSON text; 256 KiB of payload needs a text column in both vendors. */
  @Column(name = "payload_json", nullable = false, length = 1000000)
  private String payloadJson;

  @Column(name = "payload_sha256", nullable = false, length = 64)
  private String payloadSha256;

  /** Completion time read from the database clock inside the completion transaction. */
  @JdbcType(ApprovalInstantJdbcType.class)
  @Column(name = "generated_at", nullable = false)
  private Instant generatedAt;
}
