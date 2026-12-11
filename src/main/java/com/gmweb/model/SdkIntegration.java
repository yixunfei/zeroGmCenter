package com.gmweb.model;
import jakarta.persistence.*; import lombok.*;
@Entity @Table(name="sdk_integrations") @Getter @Setter @NoArgsConstructor
public class SdkIntegration { @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id; private Long tenantId = 1L; private String name; private String sdkType; private String version; private Long connectionId; @Column(length=4000) private String configJson; private boolean enabled=true; private String description; }
