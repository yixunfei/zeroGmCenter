package com.gmweb.service;

import java.util.List;
import java.util.Map;

public record OperationPreview(
    String kind,
    boolean dryRun,
    boolean valid,
    int targetCount,
    List<String> errors,
    List<String> warnings,
    Map<String, Object> normalizedBody
) {}
