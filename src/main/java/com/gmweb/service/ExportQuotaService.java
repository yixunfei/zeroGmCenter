package com.gmweb.service;

import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;

/** Reserves quota atomically and returns it when artifact creation fails. */
@Service
public class ExportQuotaService {
  private final DailyExportQuota quotas;

  public ExportQuotaService(DailyExportQuota quotas) {
    this.quotas = quotas;
  }

  public Reservation reserve(int rows) {
    long tenant = TenantContext.require();
    String day = DailyExportQuota.today();
    quotas.reserve(tenant, day, rows);
    return new Reservation(tenant, day, rows);
  }

  public final class Reservation implements AutoCloseable {
    private final long tenant;
    private final int rows;
    private final String day;
    private boolean completed;

    private Reservation(long tenant, String day, int rows) {
      this.tenant = tenant;
      this.rows = rows;
      this.day = day;
    }

    public void commit() {
      completed = true;
    }

    @Override
    public void close() {
      if (!completed && rows > 0) {
        completed = true;
        quotas.release(tenant, day, rows);
      }
    }
  }
}
