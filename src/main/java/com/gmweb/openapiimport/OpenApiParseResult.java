package com.gmweb.openapiimport;

import java.util.List;

/**
 * 解析核心的内部结果：不是公开 OpenApiParseResponse，也不宣称端点 PARSED。
 * 携带完整文档摘要（documentSha256，对原始上传字节计算）、文档级计数与解析视图；
 * 原始 path/operation 文本仅存于内部 index，toString 不含任何文档文本。
 */
public final class OpenApiParseResult {

    private final String documentSha256;
    private final int documentBytes;
    private final String openapiVersion;
    private final int paths;
    private final int schemas;
    private final int componentParameters;
    private final int ignoredUnknownFields;
    private final List<String> ignoredUnknownFieldNames;
    private final int refCount;
    private final int refBudgetUsed;
    private final OpenApiNode resolvedRoot;
    private final OpenApiOperationIndex index;

    OpenApiParseResult(String documentSha256, int documentBytes, String openapiVersion,
                       int paths, int schemas, int componentParameters,
                       int ignoredUnknownFields, List<String> ignoredUnknownFieldNames,
                       int refCount, int refBudgetUsed,
                       OpenApiNode resolvedRoot, OpenApiOperationIndex index) {
        this.documentSha256 = documentSha256;
        this.documentBytes = documentBytes;
        this.openapiVersion = openapiVersion;
        this.paths = paths;
        this.schemas = schemas;
        this.componentParameters = componentParameters;
        this.ignoredUnknownFields = ignoredUnknownFields;
        this.ignoredUnknownFieldNames = List.copyOf(ignoredUnknownFieldNames);
        this.refCount = refCount;
        this.refBudgetUsed = refBudgetUsed;
        this.resolvedRoot = resolvedRoot;
        this.index = index;
    }

    public String documentSha256() {
        return documentSha256;
    }

    public int documentBytes() {
        return documentBytes;
    }

    public String openapiVersion() {
        return openapiVersion;
    }

    public int paths() {
        return paths;
    }

    public int schemas() {
        return schemas;
    }

    public int componentParameters() {
        return componentParameters;
    }

    public int ignoredUnknownFields() {
        return ignoredUnknownFields;
    }

    /** 被忽略字段名称清单（≤100 条）；仅内部结果持有，不进错误/日志/审计。 */
    public List<String> ignoredUnknownFieldNames() {
        return ignoredUnknownFieldNames;
    }

    public int refCount() {
        return refCount;
    }

    public int refBudgetUsed() {
        return refBudgetUsed;
    }

    public OpenApiNode resolvedRoot() {
        return resolvedRoot;
    }

    public OpenApiOperationIndex index() {
        return index;
    }

    /** operationDigest 与 documentSha256 是不同字段；本核心不伪造任何 operation 摘要。 */
    @Override
    public String toString() {
        return "OpenApiParseResult{documentBytes=" + documentBytes + ", paths=" + paths
                + ", operations=" + index.operations() + ", getOperations=" + index.getOperations()
                + ", operationsWithOperationId=" + index.operationsWithOperationId()
                + ", schemas=" + schemas + ", componentParameters=" + componentParameters
                + ", ignoredUnknownFields=" + ignoredUnknownFields
                + ", refCount=" + refCount + ", refBudgetUsed=" + refBudgetUsed + "}";
    }
}
