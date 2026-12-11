package com.gmweb.repo;

import static com.gmweb.service.LegacyApprovalHint.Kind.*;
import static com.gmweb.service.LegacyApprovalHint.Outcome.*;
import static com.gmweb.service.LegacyApprovalObservationResult.Skip.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.service.*;
import jakarta.persistence.*;
import java.nio.file.*;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;

/** Runs once on H2 and once with the run-specific MySQL descriptor. */
class LegacyApprovalObservationJpaBoundaryTest {
  @Entity(name="ObserveTestExport") @Table(name="export_jobs")
  public static class CachedExport {
    @Id public Long id;
    @Column(name="status") public String status;
    public CachedExport() {}
  }

  @Test void managedEntityAndAfterCommitResourceAreIsolated() throws Exception {
    String descriptor = System.getenv("OBSERVE_JPA_MYSQL");
    boolean mysql = descriptor != null && !descriptor.isBlank();
    String url = "jdbc:h2:mem:observeJpa" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
    String user = "sa", password = "";
    if (mysql) {
      var d = new ObjectMapper().readTree(Files.readString(Path.of(descriptor)));
      String admin = d.path("url").asText(); user = d.path("username").asText();
      password = Files.readString(Path.of(d.path("passwordFile").asText())).trim();
      String schema = "H20_OBSERVE_JPA_" + Long.toUnsignedString(System.nanoTime(), 36);
      try (var c = DriverManager.getConnection(admin, user, password); var s = c.createStatement()) {
        s.execute("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        System.out.println("JPA MYSQL server=" + c.getMetaData().getDatabaseProductVersion() + " retained_schema=" + schema);
      }
      url = admin.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2")
          + (admin.contains("?") ? "&" : "?")
          + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }
    var ds = new DriverManagerDataSource(url, user, password);
    var registry = new StandardServiceRegistryBuilder().applySettings(new HibernateJpaVendorAdapter().getJpaPropertyMap())
        .applySetting("hibernate.connection.datasource", ds)
        .applySetting("hibernate.hbm2ddl.auto", "none").build();
    try (var factory = new MetadataSources(registry).addAnnotatedClass(CachedExport.class).buildMetadata().buildSessionFactory()) {
      var tx = new JpaTransactionManager(factory); tx.setDataSource(ds); tx.setJpaDialect(new HibernateJpaDialect()); tx.afterPropertiesSet();
      try (var f = new LegacyApprovalObservationFixture(ds, mysql, tx)) {
        var em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        var outer = new TransactionTemplate(tx); outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var pool = Executors.newSingleThreadExecutor();
        try {
          outer.executeWithoutResult(status -> {
            var cached = em.find(CachedExport.class, 20L);
            assertThat(cached.status).isEqualTo("PENDING_APPROVAL");
            try { pool.submit(() -> f.childState("RUNNING", "APPROVED")).get(10, TimeUnit.SECONDS); }
            catch (Exception e) { throw new AssertionError(e); }
            assertThat(em.find(CachedExport.class, 20L)).isSameAs(cached);
            assertThat(cached.status).isEqualTo("PENDING_APPROVAL");
            assertThat(f.observer.observe(f.parent(APPROVAL_PENDING, SUBMITTED, 20L)).skip()).isEqualTo(PRECONDITION_NOT_MET);
            assertThat(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED)).observation().childStatus())
                .isEqualTo(LegacyApprovalEvent.Child.RUNNING);
            assertThat(f.freshReadOnly).isTrue();
          });
          var committed = new AtomicReference<LegacyApprovalObservationResult>();
          outer.executeWithoutResult(status -> {
            f.childState("SUCCEEDED", "APPROVED");
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
              @Override public void afterCommit() { committed.set(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED))); }
            });
          });
          assertThat(committed.get().observation().childStatus()).isEqualTo(LegacyApprovalEvent.Child.SUCCEEDED);
        } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
      }
    } finally { StandardServiceRegistryBuilder.destroy(registry); }
  }
}
