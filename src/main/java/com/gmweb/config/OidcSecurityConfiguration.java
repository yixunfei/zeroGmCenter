package com.gmweb.config;

import com.gmweb.web.OidcBrowserFlow;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.util.Objects;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.NullSecurityContextRepository;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.auth.oidc.enabled", havingValue = "true")
class OidcSecurityConfiguration {
  private static final String AUTHORIZE = "/api/auth/oidc/authorize";
  private static final String CALLBACK = "/api/auth/oidc/callback";
  private static final String REGISTRATION = "gmweb";

  @Bean
  ClientRegistrationRepository oidcRegistrations(OidcSettings settings) {
    URI issuer = trustedUri(settings.getIssuer(), settings.isAllowLoopback());
    URI callback = trustedUri(settings.getRedirectUri(), settings.isAllowLoopback());
    if (settings.getClientId() == null || settings.getClientId().isBlank()
        || !Objects.equals(callback.getPath(), CALLBACK + "/" + REGISTRATION))
      throw new IllegalArgumentException("OIDC client id and the configured callback path are required");
    var registration = ClientRegistrations.fromOidcIssuerLocation(issuer.toString())
        .registrationId(REGISTRATION).clientName(settings.getProviderName()).clientId(settings.getClientId())
        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
        .redirectUri(callback.toString()).scope("openid");
    if (settings.getClientSecret() == null || settings.getClientSecret().isBlank()) {
      registration.clientAuthenticationMethod(ClientAuthenticationMethod.NONE);
    } else {
      registration.clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC).clientSecret(settings.getClientSecret());
    }
    var verified = registration.build();
    var provider = verified.getProviderDetails();
    endpointUri(provider.getAuthorizationUri(), settings.isAllowLoopback());
    endpointUri(provider.getTokenUri(), settings.isAllowLoopback());
    endpointUri(provider.getJwkSetUri(), settings.isAllowLoopback());
    String userInfo = provider.getUserInfoEndpoint().getUri();
    if (userInfo != null && !userInfo.isBlank()) endpointUri(userInfo, settings.isAllowLoopback());
    return new InMemoryClientRegistrationRepository(verified);
  }

  @Bean
  @Order(0)
  SecurityFilterChain oidcSecurity(HttpSecurity http, ClientRegistrationRepository registrations,
      OidcBrowserFlow flow) throws Exception {
    var resolver = new DefaultOAuth2AuthorizationRequestResolver(registrations, AUTHORIZE);
    if (!ClientAuthenticationMethod.NONE.equals(registrations.findByRegistrationId(REGISTRATION).getClientAuthenticationMethod()))
      resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
    return http.securityMatcher(AUTHORIZE + "/**", CALLBACK + "/**", "/api/auth/oidc/challenge", "/api/auth/oidc/finish")
        .authorizeHttpRequests(request -> request.anyRequest().permitAll())
        .securityContext(context -> context.securityContextRepository(new NullSecurityContextRepository()))
        .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
        .requestCache(cache -> cache.disable())
        .oauth2Login(login -> login
            .authorizationEndpoint(endpoint -> endpoint.authorizationRequestResolver(resolver))
            .redirectionEndpoint(endpoint -> endpoint.baseUri(CALLBACK + "/*"))
            .authorizedClientRepository(new DiscardedAuthorizedClientRepository())
            .successHandler(flow)
            .failureHandler((request, response, error) -> flow.fail(request, response)))
        .build();
  }

  private static URI trustedUri(String value, boolean allowLoopback) {
    URI uri = endpointUri(value, allowLoopback);
    if (uri.getRawQuery() != null) throw new IllegalArgumentException("Invalid OIDC URL");
    return uri;
  }

  private static URI endpointUri(String value, boolean allowLoopback) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("OIDC URL is required");
    URI uri = URI.create(value);
    boolean loopback = allowLoopback && "http".equals(uri.getScheme()) && uri.getHost() != null
        && Set.of("127.0.0.1", "[::1]").contains(uri.getHost());
    if ((!"https".equals(uri.getScheme()) && !loopback) || uri.getHost() == null || uri.getUserInfo() != null
        || uri.getRawFragment() != null) throw new IllegalArgumentException("Invalid OIDC URL");
    return uri;
  }

  private static final class DiscardedAuthorizedClientRepository implements OAuth2AuthorizedClientRepository {
    @Override
    public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String id, Authentication principal, HttpServletRequest request) {
      return null;
    }

    @Override
    public void saveAuthorizedClient(OAuth2AuthorizedClient client, Authentication principal,
        HttpServletRequest request, HttpServletResponse response) {}

    @Override
    public void removeAuthorizedClient(String id, Authentication principal, HttpServletRequest request, HttpServletResponse response) {}
  }
}
