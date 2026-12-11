package com.gmweb.service;

public record OperationResult(
    String operationId,
    String status,
    String idempotencyKey,
    int targetCount,
    String message
) {}
