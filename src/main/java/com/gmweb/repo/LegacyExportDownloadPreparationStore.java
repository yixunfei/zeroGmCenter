package com.gmweb.repo;

import com.gmweb.model.ExportJob;
import com.gmweb.service.LegacyExportDownloadLocator;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Dedicated P persistence boundary. Ordinary export queries retain their existing lock policy. */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class LegacyExportDownloadPreparationStore {
  private final EntityManager entityManager;

  public LegacyExportDownloadPreparationStore(EntityManager entityManager) {
    this.entityManager = entityManager;
  }

  public java.util.Optional<ExportJob> lockCurrent(long tenantId, LegacyExportDownloadLocator locator) {
    String predicate = locator instanceof LegacyExportDownloadLocator.ById
        ? "j.id = :locator" : "j.downloadToken = :locator";
    Object value = locator instanceof LegacyExportDownloadLocator.ById byId
        ? byId.jobId() : ((LegacyExportDownloadLocator.ByToken) locator).token();
    var rows = entityManager.createQuery(
            "select j from ExportJob j where j.tenantId = :tenant and " + predicate, ExportJob.class)
        .setParameter("tenant", tenantId).setParameter("locator", value)
        .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
    if (rows.size() != 1) return java.util.Optional.empty();
    ExportJob job = rows.get(0);
    // A locking query may return a preloaded managed entity. Refresh while holding the row lock
    // so even an existing persistence context cannot supply stale status/deadline/facts bindings.
    entityManager.refresh(job, LockModeType.PESSIMISTIC_WRITE);
    // MySQL collations may ignore case/trailing spaces; a bearer locator is an exact string.
    if (locator instanceof LegacyExportDownloadLocator.ByToken byToken
        && !java.util.Objects.equals(job.getDownloadToken(), byToken.token()))
      return java.util.Optional.empty();
    return java.util.Optional.of(job);
  }

  public void expire(long tenantId, long jobId, Instant now) {
    // Typed JPQL parameters use ExportJob's accepted Instant mapping; never save the whole entity.
    int changed = entityManager.createQuery(
            "update ExportJob j set j.status = :expired, j.updatedAt = :now"
                + " where j.tenantId = :tenant and j.id = :id and j.status = :succeeded")
        .setParameter("expired", ExportJob.EXPIRED).setParameter("now", now)
        .setParameter("tenant", tenantId).setParameter("id", jobId)
        .setParameter("succeeded", ExportJob.SUCCEEDED).executeUpdate();
    if (changed != 1) throw new IllegalStateException("Download expiry update failed");
  }
  /** Narrow C write; caller holds the explicit tenant/job lock. */
  public int incrementDownloadCount(long tenantId, long jobId) {
    int changed = entityManager.createQuery(
        "update ExportJob j set j.downloadCount = j.downloadCount + 1 where j.tenantId = :tenant and j.id = :id")
        .setParameter("tenant", tenantId).setParameter("id", jobId).executeUpdate();
    if (changed != 1) throw new IllegalStateException("Download count update failed");
    return entityManager.createQuery(
        "select j.downloadCount from ExportJob j where j.tenantId = :tenant and j.id = :id", Integer.class)
        .setParameter("tenant", tenantId).setParameter("id", jobId).getSingleResult();
  }}

