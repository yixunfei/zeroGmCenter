package com.gmweb.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties("app.auth.oidc")
@Getter
@Setter
public class OidcSettings {
  private boolean enabled;
  private boolean allowLoopback;
  private String issuer;
  private String clientId;
  private String clientSecret;
  private String redirectUri;
  private String providerName = "企业单点登录";
}
