package com.gmweb.model;
import jakarta.persistence.*; import lombok.*;
@Entity @Table(name="plugin_module_registrations", uniqueConstraints=@UniqueConstraint(name="uq_plugin_module", columnNames={"tenant_id","module_key"})) @Getter @Setter @NoArgsConstructor
public class PluginModuleRegistration { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; @Column(name="tenant_id",nullable=false) private Long tenantId; @Column(name="installation_id",nullable=false) private Long installationId; @Column(name="module_key",nullable=false,length=120) private String moduleKey; @Column(length=60) private String capability; @Column(nullable=false) private boolean enabled=true; }
