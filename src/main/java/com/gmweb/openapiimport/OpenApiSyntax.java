package com.gmweb.openapiimport;

import java.util.Locale;
import java.util.Set;

/**
 * 解析与引用共享的语法规则：固定语法段、已知 HTTP method、允许版本、六类引用白名单。
 * Parser、Resolver 与诊断路径构造共用同一套规则，避免第二套表述。
 */
public final class OpenApiSyntax {

    /** 已知 HTTP method（§9.1 计数口径的"已识别 operations"）。 */
    public static final Set<String> HTTP_METHODS =
            Set.of("get", "post", "put", "delete", "patch", "head", "options", "trace");

    /** 允许的 OpenAPI 版本（精确匹配）。 */
    public static final Set<String> ALLOWED_VERSIONS = Set.of("3.0.0", "3.0.1", "3.0.2", "3.0.3", "3.1.0");

    /**
     * 规范固定语法段（§9.1 规则 2）：nodePath 仅由这些段与序数段 [n] 构成。
     * 不在此集合且不以 x- 开头的键为用户自由键（含响应状态码键与媒体类型键），以序数表示。
     */
    public static final Set<String> FIXED_SEGMENTS = Set.of(
            "openapi", "info", "servers", "paths", "components", "webhooks",
            "schemas", "parameters", "responses", "requestBodies", "securitySchemes", "examples",
            "headers", "links", "callbacks", "pathItems",
            "get", "post", "put", "delete", "options", "head", "patch", "trace",
            "operationId", "summary", "description", "required", "deprecated", "tags",
            "requestBody", "content", "schema", "items",
            "properties", "type", "format", "nullable", "enum", "default", "example",
            "additionalProperties", "oneOf", "anyOf", "allOf",
            "security", "name", "in", "scheme", "bearerFormat", "flows",
            "url", "variables", "value", "allowEmptyValue", "style", "explode",
            "$ref", "externalDocs", "title", "version");

    /** 六类白名单：components 下允许的容器名。 */
    public static final Set<String> ALLOWED_COMPONENT_CONTAINERS =
            Set.of("schemas", "parameters", "responses", "requestBodies", "securitySchemes");

    /** §9.1 规则 3 固定 refTargetClass 枚举。 */
    public static final Set<String> REF_TARGET_CLASSES = Set.of(
            "components.examples", "components.headers", "components.links",
            "components.callbacks", "components.pathItems", "other");

    private static final String STATUS_PATTERN = "^([1-5]\\d{2}|[1-5]XX|default)$";

    /**
     * 其直接子键为文档作者命名的容器由 {@link OpenApiFieldPolicy} 的角色规则统一判定；
     * 本类只保留固定语法段、扩展判定、状态码与 method 等纯词法规则。
     */

    /** x- 扩展。 */
    public static boolean isExtension(String key) {
        return key.startsWith("x-") && key.length() > 2;
    }

    /** 响应状态码键（仅限 operation responses 映射的角色上下文使用）。 */
    public static boolean isResponseStatusCode(String key) {
        return key.matches(STATUS_PATTERN);
    }

    public static boolean isHttpMethod(String key) {
        return HTTP_METHODS.contains(key);
    }

    /** 判定 ref 是否带 scheme（RFC 3986 scheme: 形式）。 */
    public static String schemeOf(String ref) {
        int colon = ref.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        char c = ref.charAt(0);
        if (!(Character.isLetter(c))) {
            return null;
        }
        for (int i = 1; i < colon; i++) {
            char ch = ref.charAt(i);
            boolean ok = Character.isLetterOrDigit(ch) || ch == '+' || ch == '-' || ch == '.';
            if (!ok) {
                return null;
            }
        }
        return ref.substring(0, colon).toLowerCase(Locale.ROOT);
    }
}
