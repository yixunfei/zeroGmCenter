package com.gmweb.service;

import com.gmweb.model.AuditLog;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.security.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class AuditService {
  private final AuditLogRepository repo;
  @PersistenceContext private EntityManager em;

  public AuditService(AuditLogRepository repo) {
    this.repo = repo;
  }

  private long tenant() {
    return TenantContext.get() == null ? 1L : TenantContext.require();
  }

  /**
   * Records an auditable action. The game/environment scope and correlation id are
   * captured from the request context so a record can be traced across API, queue and
   * connector boundaries (roadmap 4.9).
   */
  public AuditLog record(String operator, String action, String target, String detail) {
    return repo.save(log(operator, action, target, detail));
  }

  /** USER_CREATE is on the creation transaction's connection, including its error boundary. */
  public void recordUserCreate(String operator, String target, String detail) {
    AuditLog log = log(operator, "USER_CREATE", target, detail);
    try {
      SessionImplementor session = em.unwrap(SessionImplementor.class);
      session.doWork(connection -> {
        try (var statement = connection.prepareStatement(
            "INSERT INTO audit_logs(operator,action,target,detail,tenant_id,game_id,environment_id,trace_id,created_at) VALUES(?,?,?,?,?,?,?,?,?)")) {
          statement.setString(1, log.getOperator());
          statement.setString(2, log.getAction());
          statement.setString(3, log.getTarget());
          statement.setString(4, log.getDetail());
          statement.setObject(5, log.getTenantId());
          statement.setObject(6, log.getGameId());
          statement.setObject(7, log.getEnvironmentId());
          statement.setString(8, log.getTraceId());
          bindCreatedAt(statement, log.getCreatedAt(), session);
          if (statement.executeUpdate() != 1) throw new IllegalStateException("User creation failed");
        } catch (SQLException failure) {
          throw new IllegalStateException("User creation failed");
        }
      });
    } catch (RuntimeException failure) {
      throw new IllegalStateException("User creation failed");
    }
  }

  @SuppressWarnings("unchecked")
  private void bindCreatedAt(PreparedStatement statement, Instant instant, SessionImplementor session) throws SQLException {
    // The ORM chooses different Instant JDBC binders for different dialects.
    session.getFactory().getMappingMetamodel().getEntityDescriptor(AuditLog.class)
        .findAttributeMapping("createdAt").getSingleJdbcMapping().getJdbcValueBinder()
        .bind(statement, instant, 9, session);
  }

  private AuditLog log(String operator, String action, String target, String detail) {
    AuditLog log = new AuditLog(operator, action, target, detail);
    log.setTenantId(tenant());
    log.setGameId(TenantContext.gameId());
    log.setEnvironmentId(TenantContext.environmentId());
    log.setTraceId(TenantContext.traceId());
    return log;
  }

  public List<AuditLog> all() {
    return repo.findByTenantIdOrderByCreatedAtDesc(tenant());
  }

  public List<AuditLog> search(String actor, String action, String target, String result, String traceId) {
    return repo.search(tenant(), blankToNull(actor), blankToNull(action), blankToNull(target), blankToNull(result),
        blankToNull(traceId));
  }

  public long count() {
    return repo.countByTenantId(tenant());
  }

  private String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
