package com.gmweb.model;
import jakarta.persistence.*; import lombok.*;
@Entity @Table(name="api_parameters") @Getter @Setter @NoArgsConstructor
public class ApiParameter { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; private Long tenantId = 1L; private Long apiDefinitionId; private String name; private String location="QUERY"; private String dataType="STRING"; private boolean required=false; private String defaultValue; private String description; }
