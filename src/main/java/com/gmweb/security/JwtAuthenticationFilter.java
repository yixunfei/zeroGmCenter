package com.gmweb.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.List;
import java.math.BigDecimal;
import java.util.Objects;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import com.gmweb.service.MfaService;
import com.gmweb.service.OidcAccountLinks;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
  private final JwtService jwt;
  private final com.gmweb.repo.UserRepository users;
  private final MfaService mfa;
  private final OidcAccountLinks oidc;
  private static final String OIDC_LINK_ATTRIBUTE = JwtAuthenticationFilter.class.getName() + ".oidcLink";

  public JwtAuthenticationFilter(JwtService jwt, com.gmweb.repo.UserRepository users, MfaService mfa, OidcAccountLinks oidc) {
    this.jwt = jwt;
    this.users = users;
    this.mfa = mfa;
    this.oidc = oidc;
  }
  @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
    if (LegacyApprovalReadRequestMatcher.INSTANCE.matches(req) || LegacyManualResolveRequestMatcher.INSTANCE.matches(req)) {
      try {
        authenticateRead(req);
        chain.doFilter(req, res);
      } finally { TenantContext.clear(); }
      return;
    }
    String header = req.getHeader("Authorization");
    if (header != null && header.startsWith("Bearer ")) {
      try {
        Claims claims = jwt.claims(header.substring(7));
        String username = claims.getSubject();
        String role = claims.get("role", String.class);
        long tenantId = exactLong(claims.get("tenantId"));
        var linkedSession = parseOidcLink(claims);
        var user = users.findByUsername(username).orElseThrow();
        if (!user.isEnabled() || user.getTenantId() != tenantId || !user.getRole().equals(role)
            || user.getLockedUntil() != null && user.getLockedUntil().isAfter(java.time.LocalDateTime.now())
            || exactLong(claims.get("pv")) != user.getPermissionVersion()
            || (!hasProof(claims) && mfa.requiresProof(user))
            || (linkedSession != null && !oidc.active(user, linkedSession))) throw new IllegalArgumentException("Invalid token");
        java.time.Instant proof = hasProof(claims) ? java.time.Instant.ofEpochSecond(exactLong(claims.get("mfaAt"))) : null;
        var auth = new UsernamePasswordAuthenticationToken(username, null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        auth.setDetails(tenantId);
        SecurityContextHolder.getContext().setAuthentication(auth);
        TenantContext.set(tenantId);
        TenantContext.setActor(username);
        if (proof != null) req.setAttribute(MfaStepUpPolicy.PROOF_ATTRIBUTE, proof);
        if (linkedSession != null) req.setAttribute(OIDC_LINK_ATTRIBUTE, linkedSession);
      } catch (RuntimeException ignored) { SecurityContextHolder.clearContext(); }
    }
    try { chain.doFilter(req, res); }
    finally { TenantContext.clear(); }
  }

  private record ReadClaims(String username, String role, long tenant, long permissionVersion, boolean mfaVerified,
      OidcAccountLinks.SessionLink oidcLink) {}

  private void authenticateRead(HttpServletRequest req) {
    String header = req.getHeader("Authorization");
    if (header == null || !header.startsWith("Bearer ")) return;
    ReadClaims parsed;
    try {
      Claims claims = jwt.claims(header.substring(7));
      String username = claims.getSubject();
      Object roleValue = claims.get("role");
      if (username == null || username.isBlank() || !(roleValue instanceof String role) || role.isBlank())
        throw new IllegalArgumentException("invalid claims");
      long tenant = exactLong(claims.get("tenantId"));
      long version = exactLong(claims.get("pv"));
      if (tenant <= 0) throw new IllegalArgumentException("invalid claims");
      parsed = new ReadClaims(username, role, tenant, version, hasProof(claims), parseOidcLink(claims));
    } catch (JwtException | IllegalArgumentException failure) {
      clearReadIdentity();
      return;
    }
    // User lookup and state checks deliberately remain outside the token parsing catch.
    var user = users.findByUsername(parsed.username()).orElse(null);
    if (user == null || !user.isEnabled() || !Objects.equals(user.getTenantId(), parsed.tenant())
        || !parsed.role().equals(user.getRole())
        || user.getLockedUntil() != null && user.getLockedUntil().isAfter(java.time.LocalDateTime.now())
        || user.getPermissionVersion() != parsed.permissionVersion() || (!parsed.mfaVerified() && mfa.requiresProof(user))
        || (parsed.oidcLink() != null && !oidc.active(user, parsed.oidcLink()))) {
      clearReadIdentity();
      return;
    }
    var auth = new UsernamePasswordAuthenticationToken(parsed.username(), null,
        List.of(new SimpleGrantedAuthority("ROLE_" + parsed.role())));
    auth.setDetails(parsed.tenant());
    SecurityContextHolder.getContext().setAuthentication(auth);
    TenantContext.set(parsed.tenant());
    TenantContext.setActor(parsed.username());
  }

  private static boolean hasProof(Claims claims) {
    return claims.get("mfaAt") instanceof Number value && value.longValue() > 0;
  }

  public static OidcAccountLinks.SessionLink oidcLink(HttpServletRequest request) {
    return request.getAttribute(OIDC_LINK_ATTRIBUTE) instanceof OidcAccountLinks.SessionLink link ? link : null;
  }

  private static OidcAccountLinks.SessionLink parseOidcLink(Claims claims) {
    Object id = claims.get("oidcId"), generation = claims.get("oidcGeneration");
    if (id == null && generation == null) return null;
    long value = exactLong(id), version = exactLong(generation);
    if (value <= 0 || version <= 0) throw new IllegalArgumentException("invalid OIDC claim");
    return new OidcAccountLinks.SessionLink(value, version);
  }

  private static long exactLong(Object value) {
    if (!(value instanceof Number) && !(value instanceof String)) throw new IllegalArgumentException("invalid claim");
    try { return new BigDecimal(value.toString()).longValueExact(); }
    catch (NumberFormatException | ArithmeticException failure) { throw new IllegalArgumentException("invalid claim", failure); }
  }

  private static void clearReadIdentity() {
    SecurityContextHolder.clearContext();
    String trace = TenantContext.traceId();
    TenantContext.clear();
    TenantContext.setTrace(trace);
  }
}
