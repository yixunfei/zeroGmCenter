package com.gmweb.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ScheduledJobScheduler {
  private final ScheduledJobService jobs;
  private final ScheduledJobRecoveryService recovery;
  private final boolean enabled;

  public ScheduledJobScheduler(
      ScheduledJobService jobs,
      ScheduledJobRecoveryService recovery,
      @Value("${app.scheduler.enabled:true}") boolean enabled) {
    this.jobs = jobs;
    this.recovery = recovery;
    this.enabled = enabled;
  }

  @Scheduled(fixedDelayString = "${app.scheduler.fixed-delay-ms:5000}")
  public void poll() {
    if (!enabled) return;
    if (recovery.enabled()) recovery.recoverDue();
    jobs.dispatchDue();
  }
}
