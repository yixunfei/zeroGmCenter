package com.gmweb.security;
import com.gmweb.model.User; import io.jsonwebtoken.*; import io.jsonwebtoken.security.Keys; import org.springframework.beans.factory.annotation.Value; import org.springframework.stereotype.Service; import javax.crypto.SecretKey; import java.nio.charset.StandardCharsets; import java.util.*;
@Service public class JwtService {
 private final SecretKey key; private final long expiration;
 public JwtService(@Value("${app.jwt.secret}") String secret,@Value("${app.jwt.expiration:900000}") long expiration){ if(secret==null||secret.length()<32) throw new IllegalStateException("JWT secret must be at least 32 characters"); key=Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)); this.expiration=expiration; }
 public String issue(User u){return issue(u, null);}
 public String issue(User u, java.time.Instant verifiedAt) {
   return issue(u, verifiedAt, null);
 }
 public String issue(User u, java.time.Instant verifiedAt, com.gmweb.service.OidcAccountLinks.SessionLink oidc) {
   var token = Jwts.builder().subject(u.getUsername())
       .claim("role", u.getRole()).claim("tenantId", u.getTenantId()).claim("pv", u.getPermissionVersion())
       .issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + expiration));
   if (verifiedAt != null) token.claim("mfaAt", verifiedAt.getEpochSecond());
   if (oidc != null) token.claim("oidcId", oidc.id()).claim("oidcGeneration", oidc.generation());
   return token.signWith(key).compact();
 }
 public Claims claims(String token){return Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();}
 public String username(String token){return claims(token).getSubject();}
 public String role(String token){return String.valueOf(claims(token).get("role"));}
 public long tenantId(String token){Object v=claims(token).get("tenantId"); return v instanceof Number n?n.longValue():Long.parseLong(String.valueOf(v));}
 public long permissionVersion(String token){Object v=claims(token).get("pv"); return v instanceof Number n?n.longValue():Long.parseLong(String.valueOf(v));}
}
