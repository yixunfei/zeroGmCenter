package com.gmweb.model;
import jakarta.persistence.*; import lombok.*;
@Entity @Table(name="plugin_permission_declarations", uniqueConstraints=@UniqueConstraint(name="uq_plugin_permission", columnNames={"plugin_version_id","permission_key"})) @Getter @Setter @NoArgsConstructor
public class PluginPermissionDeclaration { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; @Column(name="plugin_version_id",nullable=false) private Long pluginVersionId; @Column(name="permission_key",nullable=false,length=180) private String permissionKey; @Column(length=80) private String resource; @Column(length=80) private String action; @Column(name="risk_level",nullable=false,length=20) private String riskLevel="LOW"; @Column(nullable=false) private boolean optional=false; }
