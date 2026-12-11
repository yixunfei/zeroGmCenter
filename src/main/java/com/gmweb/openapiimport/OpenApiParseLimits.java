package com.gmweb.openapiimport;

import java.util.Objects;

/**
 * 内存解析核心的局部限额值对象。所有限额通过构造传入并设安全默认；
 * Spring 属性接线留后续端点集成卡，不在本核心内读取任何配置源。
 */
public final class OpenApiParseLimits {

    public static final int MIN_MAX_BYTES = 64 * 1024;
    public static final int MAX_MAX_BYTES = 8 * 1024 * 1024;
    public static final int DEFAULT_MAX_BYTES = 2 * 1024 * 1024;

    private final int maxBytes;
    private final int maxDepth;
    private final int maxPaths;
    private final int maxOperations;
    private final int maxSchemas;
    private final int maxComponentParameters;
    private final int maxPropertiesPerSchema;
    private final int maxParametersPerOperation;
    private final int refMaxResolutions;
    private final int refMaxMaterializedNodes;

    private OpenApiParseLimits(Builder b) {
        if (b.maxBytes < MIN_MAX_BYTES || b.maxBytes > MAX_MAX_BYTES) {
            throw new IllegalArgumentException("maxBytes out of allowed range");
        }
        this.maxBytes = b.maxBytes;
        this.maxDepth = b.maxDepth;
        this.maxPaths = b.maxPaths;
        this.maxOperations = b.maxOperations;
        this.maxSchemas = b.maxSchemas;
        this.maxComponentParameters = b.maxComponentParameters;
        this.maxPropertiesPerSchema = b.maxPropertiesPerSchema;
        this.maxParametersPerOperation = b.maxParametersPerOperation;
        this.refMaxResolutions = b.refMaxResolutions;
        this.refMaxMaterializedNodes = b.refMaxMaterializedNodes;
    }

    public static OpenApiParseLimits defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public int maxBytes() {
        return maxBytes;
    }

    public int maxDepth() {
        return maxDepth;
    }

    public int maxPaths() {
        return maxPaths;
    }

    public int maxOperations() {
        return maxOperations;
    }

    public int maxSchemas() {
        return maxSchemas;
    }

    public int maxComponentParameters() {
        return maxComponentParameters;
    }

    public int maxPropertiesPerSchema() {
        return maxPropertiesPerSchema;
    }

    public int maxParametersPerOperation() {
        return maxParametersPerOperation;
    }

    public int refMaxResolutions() {
        return refMaxResolutions;
    }

    public int refMaxMaterializedNodes() {
        return refMaxMaterializedNodes;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof OpenApiParseLimits that)) {
            return false;
        }
        return maxBytes == that.maxBytes && maxDepth == that.maxDepth && maxPaths == that.maxPaths
                && maxOperations == that.maxOperations && maxSchemas == that.maxSchemas
                && maxComponentParameters == that.maxComponentParameters
                && maxPropertiesPerSchema == that.maxPropertiesPerSchema
                && maxParametersPerOperation == that.maxParametersPerOperation
                && refMaxResolutions == that.refMaxResolutions
                && refMaxMaterializedNodes == that.refMaxMaterializedNodes;
    }

    @Override
    public int hashCode() {
        return Objects.hash(maxBytes, maxDepth, maxPaths, maxOperations, maxSchemas,
                maxComponentParameters, maxPropertiesPerSchema, maxParametersPerOperation,
                refMaxResolutions, refMaxMaterializedNodes);
    }

    /** 安全表示：只含数值，不含文档内容。 */
    @Override
    public String toString() {
        return "OpenApiParseLimits{maxBytes=" + maxBytes + ", maxDepth=" + maxDepth
                + ", maxPaths=" + maxPaths + ", maxOperations=" + maxOperations
                + ", maxSchemas=" + maxSchemas + ", maxComponentParameters=" + maxComponentParameters
                + ", maxPropertiesPerSchema=" + maxPropertiesPerSchema
                + ", maxParametersPerOperation=" + maxParametersPerOperation
                + ", refMaxResolutions=" + refMaxResolutions
                + ", refMaxMaterializedNodes=" + refMaxMaterializedNodes + "}";
    }

    public static final class Builder {
        private int maxBytes = DEFAULT_MAX_BYTES;
        private int maxDepth = 64;
        private int maxPaths = 200;
        private int maxOperations = 1000;
        private int maxSchemas = 500;
        private int maxComponentParameters = 500;
        private int maxPropertiesPerSchema = 200;
        private int maxParametersPerOperation = 50;
        private int refMaxResolutions = 10000;
        private int refMaxMaterializedNodes = 50000;

        private Builder() {
        }

        public Builder maxBytes(int value) {
            this.maxBytes = value;
            return this;
        }

        public Builder maxDepth(int value) {
            this.maxDepth = requirePositive(value);
            return this;
        }

        public Builder maxPaths(int value) {
            this.maxPaths = requirePositive(value);
            return this;
        }

        public Builder maxOperations(int value) {
            this.maxOperations = requirePositive(value);
            return this;
        }

        public Builder maxSchemas(int value) {
            this.maxSchemas = requirePositive(value);
            return this;
        }

        public Builder maxComponentParameters(int value) {
            this.maxComponentParameters = requirePositive(value);
            return this;
        }

        public Builder maxPropertiesPerSchema(int value) {
            this.maxPropertiesPerSchema = requirePositive(value);
            return this;
        }

        public Builder maxParametersPerOperation(int value) {
            this.maxParametersPerOperation = requirePositive(value);
            return this;
        }

        public Builder refMaxResolutions(int value) {
            this.refMaxResolutions = requirePositive(value);
            return this;
        }

        public Builder refMaxMaterializedNodes(int value) {
            this.refMaxMaterializedNodes = requirePositive(value);
            return this;
        }

        public OpenApiParseLimits build() {
            return new OpenApiParseLimits(this);
        }

        private static int requirePositive(int value) {
            if (value <= 0) {
                throw new IllegalArgumentException("limit must be positive");
            }
            return value;
        }
    }
}
