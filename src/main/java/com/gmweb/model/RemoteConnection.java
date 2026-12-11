package com.gmweb.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;
import lombok.*;

@Entity @Table(name="remote_connections") @Getter @Setter @NoArgsConstructor
public class RemoteConnection {
  @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
  private Long tenantId = 1L;
  @Column(nullable=false,unique=true) private String name;
  @Column(name="base_url",nullable=false,length=1000) private String baseUrl;
  private String authType="NONE";
  @Column(name="auth_header",length=100) private String authHeader="X-API-Key";
  private Long secretReferenceId;
  private boolean enabled=true;
  private String description;
  @Version @JsonProperty(access = JsonProperty.Access.READ_ONLY)
  private long version;
}
