package com.gmweb.model;
import jakarta.persistence.*; import lombok.*; import java.time.Instant;
@Entity @Table(name="plugin_manifests") @Getter @Setter @NoArgsConstructor
public class PluginManifest { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; @Column(name="plugin_key",nullable=false,unique=true,length=128) private String pluginKey; @Column(nullable=false,length=160) private String displayName; @Column(length=160) private String publisher; @Column(length=500) private String description; @Column(nullable=false) private int manifestSchemaVersion=1; @Column(nullable=false,length=30) private String trustLevel="VERIFIED"; @Column(nullable=false) private boolean enabled=true; @Column(nullable=false) private Instant createdAt=Instant.now(); }
