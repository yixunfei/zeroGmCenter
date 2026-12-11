package com.gmweb.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Recovery replicas can verify restored data while every scheduled worker remains paused. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "app.worker.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class WorkerSchedulingConfiguration {}
