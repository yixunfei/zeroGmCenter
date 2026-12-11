package com.gmweb.routing.cache;

/** A successful management write can change the preview evidence for this tenant. */
public record PreviewCacheDependenciesChanged(long tenantId) {}
