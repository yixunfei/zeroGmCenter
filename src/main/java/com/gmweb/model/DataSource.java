package com.gmweb.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "data_sources")
@Getter @Setter @NoArgsConstructor
public class DataSource {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
  private Long tenantId = 1L;
  private String name;
  private String sourceType;
  private String databaseType;
  private Long connectionId;
  private String databaseUrl;
  private String databaseUsername;
  private Long passwordSecretReferenceId;
  @Column(length = 4000) private String configJson;
  private boolean enabled = true;
  private String description;
  private Instant lastTestedAt;
  private Boolean lastTestSuccess;
  @Column(length = 500) private String lastTestError;
  @JsonIgnore @Column(length = 4000) private String connectionOptions;
  @JsonIgnore @Column(length = 4000) private String encryptedPassword;
  @Version private long configVersion;
}
