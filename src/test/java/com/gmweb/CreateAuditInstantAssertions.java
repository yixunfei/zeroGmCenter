package com.gmweb;

import static org.junit.jupiter.api.Assertions.*;

import com.gmweb.model.AuditLog;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import com.gmweb.service.UserService;
import com.mysql.cj.jdbc.JdbcConnection;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.util.TimeZone;
import org.hibernate.Session;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Shared assertions for committed ORM readback, used with the real dialect fixtures. */
final class CreateAuditInstantAssertions {
  private CreateAuditInstantAssertions() {}

  static void direct(AuditService audit, AuditLogRepository logs, PlatformTransactionManager manager, EntityManager em) {
    TenantContext.set(1L);
    Instant before = Instant.now();
    new TransactionTemplate(manager).executeWithoutResult(status -> {
      describeConnection(em);
      audit.record("instant-test", "INSTANT_CONTROL", "instant-control", "control");
      audit.recordUserCreate("instant-test", "instant-direct", "control");
    });
    Instant after = Instant.now();
    Instant control = row(logs, "instant-control").getCreatedAt();
    Instant created = row(logs, "instant-direct").getCreatedAt();
    System.out.printf("INSTANT direct before=%s after=%s orm=%s create=%s delta=%d seconds%n",
        before, after, control, created, Duration.between(control, created).getSeconds());
    inWindow(before, after, control, "existing ORM control");
    inWindow(before, after, created, "direct USER_CREATE");
    assertTrue(Duration.between(control, created).abs().compareTo(Duration.between(before, after).plusSeconds(2)) <= 0,
        "direct USER_CREATE differs from the ORM control");
  }

  static void service(UserService users, AuditLogRepository logs, String username) {
    TenantContext.set(1L);
    TenantContext.setGame(17L);
    TenantContext.setEnvironment(23L);
    TenantContext.setTrace("instant-trace");
    Instant before = Instant.now();
    users.create("instant-operator", username, "Strong123!", " viewer ");
    Instant after = Instant.now();
    AuditLog row = row(logs, username);
    System.out.printf("INSTANT service before=%s after=%s created=%s%n", before, after, row.getCreatedAt());
    inWindow(before, after, row.getCreatedAt(), "committed UserService USER_CREATE");
    assertEquals("instant-operator", row.getOperator());
    assertEquals("USER_CREATE", row.getAction());
    assertEquals("role=VIEWER", row.getDetail());
    assertEquals(1L, row.getTenantId());
    assertEquals(17L, row.getGameId());
    assertEquals(23L, row.getEnvironmentId());
    assertEquals("instant-trace", row.getTraceId());
  }

  private static AuditLog row(AuditLogRepository logs, String target) {
    var rows = logs.findAll().stream().filter(log -> target.equals(log.getTarget())).toList();
    assertEquals(1, rows.size(), "one committed audit row for " + target);
    return rows.get(0);
  }

  private static void inWindow(Instant before, Instant after, Instant actual, String label) {
    // MySQL's existing TIMESTAMP column has second precision; H2 can round fractions.
    assertNotNull(actual, label);
    assertFalse(actual.isBefore(before.minusSeconds(1)), label + " precedes operation window: " + actual);
    assertFalse(actual.isAfter(after.plusSeconds(1)), label + " follows operation window: " + actual);
  }

  private static void describeConnection(EntityManager em) {
    var session = em.unwrap(SessionImplementor.class);
    System.out.println("INSTANT ORM JDBC type=" + session.getFactory().getMappingMetamodel()
        .getEntityDescriptor(AuditLog.class).findAttributeMapping("createdAt").getSingleJdbcMapping()
        .getJdbcType().getClass().getSimpleName());
    em.unwrap(Session.class).doWork(connection -> {
      var metadata = connection.getMetaData();
      System.out.printf("INSTANT environment JVM=%s database=%s %s driver=%s %s%n",
          TimeZone.getDefault().getID(), metadata.getDatabaseProductName(), metadata.getDatabaseProductVersion(),
          metadata.getDriverName(), metadata.getDriverVersion());
      if ("MySQL".equals(metadata.getDatabaseProductName())) {
        var props = connection.unwrap(JdbcConnection.class).getPropertySet();
        System.out.printf("INSTANT mysql connectionTimeZone=%s forceConnectionTimeZoneToSession=%s preserveInstants=%s%n",
            props.getProperty("connectionTimeZone").getValue(),
            props.getProperty("forceConnectionTimeZoneToSession").getValue(),
            props.getProperty("preserveInstants").getValue());
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT @@session.time_zone, @@system_time_zone, @@global.time_zone")) {
          assertTrue(rows.next());
          System.out.printf("INSTANT mysql session=%s system=%s global=%s%n",
              rows.getString(1), rows.getString(2), rows.getString(3));
        }
      } else {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT CURRENT_TIMESTAMP")) {
          assertTrue(rows.next());
          System.out.println("INSTANT database current timestamp with offset=" + rows.getString(1));
        }
      }
    });
  }
}
