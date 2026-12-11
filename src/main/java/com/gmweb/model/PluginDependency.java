package com.gmweb.model;
import jakarta.persistence.*; import lombok.*;
@Entity @Table(name="plugin_dependencies", uniqueConstraints=@UniqueConstraint(name="uq_plugin_dependency", columnNames={"plugin_version_id","dependency_plugin_key"})) @Getter @Setter @NoArgsConstructor
public class PluginDependency { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; @Column(name="plugin_version_id",nullable=false) private Long pluginVersionId; @Column(name="dependency_plugin_key",nullable=false,length=128) private String dependencyPluginKey; @Column(name="version_constraint",nullable=false,length=60) private String versionConstraint; @Column(nullable=false) private boolean optional=false; }
