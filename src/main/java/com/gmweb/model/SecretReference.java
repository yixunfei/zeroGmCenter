package com.gmweb.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "secret_references")
@Getter @Setter @NoArgsConstructor
public class SecretReference {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id; private Long tenantId = 1L;
  @Column(nullable = false, unique = true) private String name;
  @Column(nullable = false, length = 50) private String provider = "ENV";
  /** Environment variable name or provider-specific reference. Never a secret value for new records. */
  @Column(length = 255) private String reference;
  /** Legacy plaintext column, readable only for pre-migration records. */
  @Column(name = "secret_key", length = 255) private String secretKey;
  private boolean enabled = true;
  private String description;
  @Version @JsonProperty(access = JsonProperty.Access.READ_ONLY)
  private long version;
}
