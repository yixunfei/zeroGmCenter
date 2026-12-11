package com.gmweb.openapiimport;

import java.io.InputStream;

/**
 * 受限 OpenAPI 文档内存解析核心（D06 §3.1/§3.2 的 Parser 编排）：
 * 输入/编码/大小 → 严格 JSON 或 YAML 1.2 安全子集 → 版本/形状 → 引用解析 →
 * 结构限额与文档级计数。构造器只接收限额值对象；无 HttpClient/DNS/File/Path/
 * 数据库/凭据协作者，零 IO、零网络、零持久化。
 * 本核心不开放任何端点，不产生公开 OpenApiParseResponse。
 */
public final class OpenApiDocumentParser {

    private final OpenApiParseLimits limits;

    public OpenApiDocumentParser(OpenApiParseLimits limits) {
        this.limits = limits;
    }

    public OpenApiDocumentParser() {
        this(OpenApiParseLimits.defaults());
    }

    public OpenApiParseResult parse(byte[] bytes) {
        return parseInput(OpenApiDocumentSource.fromBytes(bytes, limits));
    }

    public OpenApiParseResult parse(InputStream stream) {
        return parseInput(OpenApiDocumentSource.fromStream(stream, limits));
    }

    private OpenApiParseResult parseInput(OpenApiDocumentSource.RawInput input) {
        OpenApiNode root = readTree(input.content());
        validateRootShape(root);
        String version = validateVersion(root);
        OpenApiRefResolver resolver = new OpenApiRefResolver(limits);
        OpenApiRefResolver.RefResolution refs = resolver.resolve(root);
        OpenApiUnknownFieldCollector unknown = new OpenApiUnknownFieldCollector();
        unknown.collect(root);
        OpenApiStructureLimits.checkPathsSize(root, limits);
        OpenApiStructureLimits.checkComponentsSizes(refs.resolvedRoot(), limits);
        OpenApiStructureLimits.checkPropertiesPerSchema(refs.resolvedRoot(), limits,
                new OpenApiStructureLimits.Depth());
        OpenApiOperationIndex index = OpenApiOperationIndex.build(refs.resolvedRoot(), limits);
        return new OpenApiParseResult(input.documentSha256(), input.size(), version,
                pathsCount(root), schemasCount(refs.resolvedRoot()),
                componentParametersCount(refs.resolvedRoot()),
                unknown.count(), unknown.namesCapped(),
                refs.refCount(), refs.refBudgetUsed(), refs.resolvedRoot(), index);
    }

    private OpenApiNode readTree(char[] content) {
        char first = firstMeaningfulChar(content);
        if (first == '{' || first == '[') {
            return new JsonTreeReader(limits).read(content);
        }
        return new YamlTreeReader(limits).read(content);
    }

    private static char firstMeaningfulChar(char[] content) {
        for (char c : content) {
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n' && c != '﻿') {
                return c;
            }
        }
        return '\0';
    }

    private static void validateRootShape(OpenApiNode root) {
        if (root == null || !root.isObject()) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_SHAPE_INVALID, root == null ? 1 : root.line(), null));
        }
        OpenApiNode paths = root.field("paths");
        if (paths == null || !paths.isObject()) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_SHAPE_INVALID, root.line(), "paths"));
        }
    }

    private static String validateVersion(OpenApiNode root) {
        OpenApiNode openapi = root.field("openapi");
        if (openapi == null) {
            // Swagger 2.0（无 openapi 字段）与未列版本一律拒绝
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_VERSION_UNSUPPORTED, root.line(), "openapi"));
        }
        if (!openapi.isString()) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_SHAPE_INVALID, root.line(), "openapi"));
        }
        String version = openapi.scalarText();
        if (!OpenApiSyntax.ALLOWED_VERSIONS.contains(version)) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_VERSION_UNSUPPORTED, root.line(), "openapi"));
        }
        return version;
    }

    private static int pathsCount(OpenApiNode root) {
        // 只计非 IGNORED 的有效 path-item 条目（CORE-UNKNOWN-03，与限额共用同一口径）
        return OpenApiStructureLimits.effectivePathItemCount(root.field("paths"));
    }

    private static int schemasCount(OpenApiNode resolvedRoot) {
        return containerCount(resolvedRoot, "schemas");
    }

    private static int componentParametersCount(OpenApiNode resolvedRoot) {
        return containerCount(resolvedRoot, "parameters");
    }

    private static int containerCount(OpenApiNode resolvedRoot, String key) {
        OpenApiNode components = resolvedRoot.field("components");
        if (components == null || !components.isObject()) {
            return 0;
        }
        OpenApiNode container = components.field(key);
        return container != null && container.isObject() ? container.fieldCount() : 0;
    }
}
