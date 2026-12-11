package com.gmweb.datasource;

import java.time.Instant;

public record ConnectionView(long id, String name, String description, ConnectionSettings settings,
    boolean enabled, boolean passwordConfigured, long version, Instant lastTestedAt,
    Boolean lastTestSuccess, String lastTestError) {}
