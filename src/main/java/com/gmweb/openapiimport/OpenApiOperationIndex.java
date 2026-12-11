package com.gmweb.openapiimport;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 内部 operation 索引：method + 文档 path 定位；pathItem 本地引用已在解析视图中展开，
 * 按使用位置计数。文档级计数口径（§9.1）：operations=全部已识别 method、getOperations
 * 仅 GET、operationsWithOperationId 统计全部声明 operationId 的 operation（含非 GET）。
 * 原始 path 文本仅存在于内部结构；toString 只含计数，不含任何文档文本。
 */
public final class OpenApiOperationIndex {

    /** 单个已识别 operation 的内部条目（path 为文档字面量，仅内部使用，不进诊断/日志）。 */
    public static final class OperationEntry {
        private final String method;
        private final String path;
        private final String nodePath;
        private final OpenApiNode node;
        private final boolean operationIdPresent;

        OperationEntry(String method, String path, String nodePath, OpenApiNode node, boolean operationIdPresent) {
            this.method = method;
            this.path = path;
            this.nodePath = nodePath;
            this.node = node;
            this.operationIdPresent = operationIdPresent;
        }

        /** 规范化大写 method（无用户可控字符）。 */
        public String method() {
            return method;
        }

        /** operationKey = "&lt;METHOD&gt; &lt;canonicalPath&gt;"；仅内部解析结构。 */
        public String operationKey() {
            return method + " " + path;
        }

        public String nodePath() {
            return nodePath;
        }

        public OpenApiNode node() {
            return node;
        }

        public boolean operationIdPresent() {
            return operationIdPresent;
        }
    }

    private final List<OperationEntry> entries;

    private OpenApiOperationIndex(List<OperationEntry> entries) {
        this.entries = entries;
    }

    static OpenApiOperationIndex build(OpenApiNode resolvedRoot, OpenApiParseLimits limits) {
        List<OperationEntry> entries = new ArrayList<>();
        OpenApiNode paths = resolvedRoot.field("paths");
        if (paths != null && paths.isObject()) {
            int pathIndex = 0;
            for (Map.Entry<String, OpenApiNode> pathEntry : paths.fields().entrySet()) {
                // paths 下的扩展/未知条目不产生 operation（与视图过滤共用 FieldPolicy 规则）
                if (OpenApiFieldPolicy.disposition(OpenApiFieldPolicy.Role.PATHS, pathEntry.getKey())
                        == OpenApiFieldPolicy.Disposition.IGNORED) {
                    continue;
                }
                collectPathItem(entries, pathEntry.getKey(), pathEntry.getValue(), pathIndex, limits);
                pathIndex++;
            }
        }
        if (entries.size() > limits.maxOperations()) {
            throw new OpenApiParseException(OpenApiDiagnostic.limit(
                    OpenApiErrorCode.OPENAPI_LIMIT_OPERATIONS_EXCEEDED, "paths",
                    limits.maxOperations(), limits.maxOperations() + 1));
        }
        return new OpenApiOperationIndex(entries);
    }

    private static void collectPathItem(List<OperationEntry> entries, String path, OpenApiNode pathItem,
                                        int pathIndex, OpenApiParseLimits limits) {
        if (pathItem == null || !pathItem.isObject()) {
            return;
        }
        for (Map.Entry<String, OpenApiNode> field : pathItem.fields().entrySet()) {
            if (OpenApiSyntax.isHttpMethod(field.getKey())) {
                entries.add(operationEntry(field.getKey(), path, pathIndex, field.getValue(), limits));
            }
        }
    }

    private static OperationEntry operationEntry(String methodKey, String path, int pathIndex,
                                                 OpenApiNode operation, OpenApiParseLimits limits) {
        String method = methodKey.toUpperCase(Locale.ROOT);
        String nodePath = "paths[" + pathIndex + "]." + methodKey;
        OpenApiNode parameters = operation.field("parameters");
        if (parameters != null && parameters.isArray()
                && parameters.itemCount() > limits.maxParametersPerOperation()) {
            throw new OpenApiParseException(OpenApiDiagnostic.limit(
                    OpenApiErrorCode.OPENAPI_LIMIT_PARAMETERS_EXCEEDED, nodePath,
                    limits.maxParametersPerOperation(), limits.maxParametersPerOperation() + 1));
        }
        OpenApiNode operationId = operation.field("operationId");
        boolean idPresent = operationId != null && operationId.isString();
        return new OperationEntry(method, path, nodePath, operation, idPresent);
    }

    public List<OperationEntry> entries() {
        return new ArrayList<>(entries);
    }

    /** operations：全部已识别 HTTP operations，不分 method。 */
    public int operations() {
        return entries.size();
    }

    /** getOperations：仅 method=GET。 */
    public int getOperations() {
        int count = 0;
        for (OperationEntry entry : entries) {
            if (entry.method().equals("GET")) {
                count++;
            }
        }
        return count;
    }

    /** operationsWithOperationId：全部声明 operationId 的 operations，含非 GET。 */
    public int operationsWithOperationId() {
        int count = 0;
        for (OperationEntry entry : entries) {
            if (entry.operationIdPresent()) {
                count++;
            }
        }
        return count;
    }

    public OperationEntry find(String operationKey) {
        for (OperationEntry entry : entries) {
            if (entry.operationKey().equals(operationKey)) {
                return entry;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        return "OpenApiOperationIndex{operations=" + operations() + ", getOperations=" + getOperations()
                + ", operationsWithOperationId=" + operationsWithOperationId() + "}";
    }
}
