package com.gmweb.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

class WorkerSchedulingConfigurationTest {
  private final ApplicationContextRunner runner = new ApplicationContextRunner()
      .withUserConfiguration(WorkerSchedulingConfiguration.class, Worker.class);

  @Test
  void schedulesWorkersByDefault() {
    runner.run(context -> assertThat(context.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks()).hasSize(1));
  }

  @Test
  void pausedDeploymentDoesNotRegisterScheduledJobs() {
    runner.withPropertyValues("app.worker.scheduling.enabled=false")
        .run(context -> assertThat(context).hasSingleBean(Worker.class).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class));
  }

  static class Worker {
    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    void poll() {}
  }
}
