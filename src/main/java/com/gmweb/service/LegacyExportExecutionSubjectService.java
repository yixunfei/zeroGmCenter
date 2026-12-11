package com.gmweb.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.security.TenantContext;
import com.gmweb.model.TenantMember;
import jakarta.persistence.EntityManagerFactory;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/** One fresh execution-time view of the requested subject, grant and target relations. */
@Service
public class LegacyExportExecutionSubjectService {
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  private final JdbcTemplate jdbc;
  private final EntityManagerFactory entityManagerFactory;

  public LegacyExportExecutionSubjectService(JdbcTemplate jdbc, EntityManagerFactory entityManagerFactory) {
    this.jdbc = jdbc;
    this.entityManagerFactory = entityManagerFactory;
  }

  enum Decision { ALLOWED, DENIED, UNAVAILABLE }
  record Request(LegacyArtifactScope scope, Map<String, Object> parameters) {}

  /** Parse scope from the same JSON tree as the remaining query, without lossy number conversion. */
  Request parse(String raw) {
    try {
      JsonNode root = JSON.readTree(raw == null ? "{}" : raw);
      if (root == null || !root.isObject()) throw new InvalidSubject();
      Long game = id(root.get("_gameId"));
      Long environment = id(root.get("_environmentId"));
      Long zone = id(root.get("_zoneId"));
      @SuppressWarnings("unchecked")
      Map<String, Object> values = JSON.convertValue(root, LinkedHashMap.class);
      values.remove("_gameId");
      values.remove("_environmentId");
      values.remove("_zoneId");
      return new Request(new LegacyArtifactScope(game, environment, zone), values);
    } catch (InvalidSubject e) {
      throw e;
    } catch (Exception e) {
      throw new InvalidSubject();
    }
  }

  private static Long id(JsonNode value) {
    if (value == null || value.isNull()) return null;
    if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0)
      return value.longValue();
    if (value.isTextual() && value.textValue().matches("[1-9][0-9]*")) {
      try { return Long.valueOf(value.textValue()); } catch (NumberFormatException ignored) { }
    }
    throw new InvalidSubject();
  }

  static final class InvalidSubject extends RuntimeException {
    InvalidSubject() { super("EXPORT_SUBJECT_NOT_AUTHORIZED"); }
  }

  Decision review(Long tenant, String name, LegacyArtifactScope scope, Authentication auth) {
    if (tenant == null || tenant <= 0 || name == null || name.isBlank()
        || scope == null || !Objects.equals(TenantContext.gameId(), scope.gameId())
        || !Objects.equals(TenantContext.environmentId(), scope.environmentId())
        || !Objects.equals(TenantContext.zoneId(), scope.zoneId())
        || "system".equalsIgnoreCase(name) || "anonymousUser".equalsIgnoreCase(name)
        || "anonymous".equalsIgnoreCase(name)
        || !Objects.equals(TenantContext.get(), tenant) || !Objects.equals(TenantContext.actor(), name)
        || auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken
        || !Objects.equals(auth.getName(), name) || !Objects.equals(auth.getDetails(), tenant))
      return Decision.DENIED;
    Instant now = Instant.now();
    try (Session session = entityManagerFactory.unwrap(SessionFactory.class).openSession()) {
      var hibernate = session.unwrap(SessionImplementor.class);
      var expiresExtractor = hibernate.getFactory().getMappingMetamodel()
          .getEntityDescriptor(TenantMember.class).findAttributeMapping("expiresAt")
          .getSingleJdbcMapping().getJdbcValueExtractor();
      // A single statement sees the user, membership, same-assignment grant and every parent in
      // one database view. Java comparisons enforce exact spelling even on insensitive collations.
      return jdbc.query(SQL, (rs, row) -> {
            Instant expires = (Instant) expiresExtractor.extract(rs, rs.findColumn("member_expires_at"), hibernate);
            return (expires == null || expires.isAfter(now)) && matches(rs, name, scope);
          }, scope.gameId(), scope.environmentId(), scope.zoneId(), tenant, name)
          .stream().anyMatch(Boolean::booleanValue) ? Decision.ALLOWED : Decision.DENIED;
    } catch (RuntimeException failure) {
      return Decision.UNAVAILABLE;
    }
  }

  private static final String SQL = """
      SELECT u.username, p.permission_key, s.scope_type, s.scope_key, m.expires_at AS member_expires_at,
             g.id AS game_id, e.id AS env_id, e.game_id AS env_game, eg.id AS env_game_valid,
             z.id AS zone_id, z.game_id AS zone_game, z.environment_id AS zone_env,
             ze.id AS zone_env_valid, ze.game_id AS zone_env_game, zg.id AS zone_game_valid
      FROM users u
      JOIN tenant_members m ON m.user_id=u.id AND m.tenant_id=u.tenant_id
      JOIN member_role_assignments a ON a.tenant_member_id=m.id AND a.enabled=TRUE
      JOIN roles r ON r.id=a.role_id AND r.enabled=TRUE AND (r.tenant_id IS NULL OR r.tenant_id=u.tenant_id)
      JOIN role_permissions rp ON rp.role_id=r.id
      JOIN permissions p ON p.id=rp.permission_id AND p.enabled=TRUE AND p.permission_key='export:request'
      JOIN resource_scopes s ON s.id=a.scope_id AND s.enabled=TRUE AND s.tenant_id=u.tenant_id
      LEFT JOIN games g ON g.id=? AND g.tenant_id=u.tenant_id AND g.enabled=TRUE
      LEFT JOIN game_environments e ON e.id=? AND e.tenant_id=u.tenant_id AND e.enabled=TRUE
      LEFT JOIN games eg ON eg.id=e.game_id AND eg.tenant_id=u.tenant_id AND eg.enabled=TRUE
      LEFT JOIN zone z ON z.id=? AND z.tenant_id=u.tenant_id AND z.enabled=TRUE
      LEFT JOIN game_environments ze ON ze.id=z.environment_id AND ze.tenant_id=u.tenant_id AND ze.enabled=TRUE
      LEFT JOIN games zg ON zg.id=z.game_id AND zg.tenant_id=u.tenant_id AND zg.enabled=TRUE
      WHERE u.tenant_id=? AND u.username=? AND u.enabled=TRUE AND m.enabled=TRUE
        AND m.offboarded_at IS NULL
      """;

  private static boolean matches(ResultSet rs, String name, LegacyArtifactScope scope) throws SQLException {
    if (!name.equals(rs.getString("username")) || !"export:request".equals(rs.getString("permission_key")))
      return false;
    Long game = scope.gameId(), env = scope.environmentId(), zone = scope.zoneId();
    if (game != null && number(rs, "game_id") == null) return false;
    if (env != null && (number(rs, "env_id") == null || number(rs, "env_game_valid") == null
        || (game != null && !game.equals(number(rs, "env_game"))))) return false;
    if (zone != null && (number(rs, "zone_id") == null || number(rs, "zone_env_valid") == null
        || number(rs, "zone_game_valid") == null
        || !Objects.equals(number(rs, "zone_game"), number(rs, "zone_env_game"))
        || (game != null && !game.equals(number(rs, "zone_game")))
        || (env != null && !env.equals(number(rs, "zone_env"))))) return false;
    String type = rs.getString("scope_type"), key = rs.getString("scope_key");
    return ("TENANT".equals(type) && "*".equals(key))
        || ("GAME".equals(type) && game != null && game.toString().equals(key))
        || ("ENVIRONMENT".equals(type) && env != null && env.toString().equals(key))
        || ("ZONE".equals(type) && zone != null && zone.toString().equals(key));
  }

  private static Long number(ResultSet rs, String column) throws SQLException {
    long value = rs.getLong(column);
    return rs.wasNull() ? null : value;
  }
}
