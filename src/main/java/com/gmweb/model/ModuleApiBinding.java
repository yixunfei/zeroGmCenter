package com.gmweb.model;
import jakarta.persistence.*; import lombok.*;
@Entity @Table(name="module_api_bindings") @Getter @Setter @NoArgsConstructor
public class ModuleApiBinding { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; private Long tenantId = 1L; private String moduleKey; private Long apiDefinitionId; private boolean enabled=true; private int sortOrder=0; }
