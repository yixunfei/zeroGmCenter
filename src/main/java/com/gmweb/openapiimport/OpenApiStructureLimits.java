package com.gmweb.openapiimport;

import java.util.Map;

/**
 * 结构限额共享检查（D06 §3.1）：paths/components 尺寸与单 schema 属性数。
 * 计数与诊断规则全仓唯一，Parser 与索引共用。
 */
final class OpenApiStructureLimits {

    private OpenApiStructureLimits() {
    }

    /**
     * 有效 path-item 条目数：复用 {@link OpenApiFieldPolicy.Role#PATHS} 的键处置，
     * 只统计非 IGNORED 条目；被忽略的扩展/未知键不消耗 paths 限额、不进入文档 paths 计数
     * （CORE-UNKNOWN-03 唯一口径，Parser 与限额共用）。未知子树仍由统一策略计数并参与
     * 原始字节/深度安全检查。
     */
    static int effectivePathItemCount(OpenApiNode paths) {
        int count = 0;
        for (String key : paths.fields().keySet()) {
            if (OpenApiFieldPolicy.disposition(OpenApiFieldPolicy.Role.PATHS, key)
                    != OpenApiFieldPolicy.Disposition.IGNORED) {
                count++;
            }
        }
        return count;
    }

    static void checkPathsSize(OpenApiNode root, OpenApiParseLimits limits) {
        OpenApiNode paths = root.field("paths");
        if (paths == null || !paths.isObject()) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_SHAPE_INVALID, root.line(), "paths"));
        }
        if (effectivePathItemCount(paths) > limits.maxPaths()) {
            throw new OpenApiParseException(OpenApiDiagnostic.limit(
                    OpenApiErrorCode.OPENAPI_LIMIT_PATHS_EXCEEDED, "paths",
                    limits.maxPaths(), limits.maxPaths() + 1));
        }
    }

    static void checkComponentsSizes(OpenApiNode resolvedRoot, OpenApiParseLimits limits) {
        OpenApiNode components = resolvedRoot.field("components");
        if (components == null || !components.isObject()) {
            return;
        }
        checkContainer(components, "schemas", limits.maxSchemas(),
                OpenApiErrorCode.OPENAPI_LIMIT_SCHEMAS_EXCEEDED, limits);
        checkContainer(components, "parameters", limits.maxComponentParameters(),
                OpenApiErrorCode.OPENAPI_LIMIT_PARAMETERS_EXCEEDED, limits);
    }

    private static void checkContainer(OpenApiNode components, String key, int limit,
                                       OpenApiErrorCode code, OpenApiParseLimits limits) {
        OpenApiNode container = components.field(key);
        if (container != null && container.isObject() && container.fieldCount() > limit) {
            throw new OpenApiParseException(OpenApiDiagnostic.limit(
                    code, "components." + key, limit, limit + 1));
        }
    }

    /** 单 schema 属性数 ≤ maxPropertiesPerSchema（在解析视图上遍历）。 */
    static void checkPropertiesPerSchema(OpenApiNode node, OpenApiParseLimits limits, Depth depth) {
        if (depth.value > limits.maxDepth()) {
            return; // 深度上限已在建树阶段保证
        }
        depth.value++;
        if (node.isObject()) {
            checkSchemaProperties(node, limits);
            for (Map.Entry<String, OpenApiNode> entry : node.fields().entrySet()) {
                checkPropertiesPerSchema(entry.getValue(), limits, depth);
            }
        } else if (node.isArray()) {
            for (OpenApiNode item : node.items()) {
                checkPropertiesPerSchema(item, limits, depth);
            }
        }
        depth.value--;
    }

    private static void checkSchemaProperties(OpenApiNode node, OpenApiParseLimits limits) {
        OpenApiNode properties = node.field("properties");
        if (properties != null && properties.isObject() && properties.fieldCount() > limits.maxPropertiesPerSchema()) {
            throw new OpenApiParseException(OpenApiDiagnostic.limit(
                    OpenApiErrorCode.OPENAPI_LIMIT_SCHEMAS_EXCEEDED, null,
                    limits.maxPropertiesPerSchema(), limits.maxPropertiesPerSchema() + 1));
        }
    }

    /** 可变深度计数器（遍历辅助）。 */
    static final class Depth {
        private int value;

        int value() {
            return value;
        }
    }
}
