package com.gmweb.openapiimport;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 鉴权支持子集判定与安全结构投影（D06 §3.4）：支持 apiKey+in:header 与 http+scheme:bearer；
 * basic/oauth2/openIdConnect/mutualTLS、未知/非字符串 type 一律 OPENAPI_AUTH_UNSUPPORTED，
 * 不降级 NONE。securitySchemes 只按白名单提取 type/name/in/scheme；description/example/
 * default/x- 及未知字段的子树值永不进入本投影（结构化提取而非解析后删除）。
 * 纯内存结构类：构造无 HttpClient/DNS/File/Path/数据库/凭据依赖，零 IO、零网络。
 */
public final class OpenApiAuthMapper {

    /** 稳定错误码（§5.1 鉴权类）：AuthMapper 拒绝一律使用本码。 */
    public static final String CODE_UNSUPPORTED = "OPENAPI_AUTH_UNSUPPORTED";

    /**
     * securityScheme 结构白名单投影。schemeKey 为文档作者命名的 scheme 标识
     * （仅成功展示面使用，§6.2）；supported 为固定判定结果，非安全值。
     */
    public record SchemeProjection(String schemeKey, String type, String name, String in,
                                   String scheme, boolean supported) {

        /** 安全表示：不含 description/example/x- 子树值与凭据材料。 */
        @Override
        public String toString() {
            return "SchemeProjection{type=" + type + ", in=" + in + ", scheme=" + scheme
                    + ", supported=" + supported + "}";
        }
    }

    /** 要求评估失败：固定码 + 序数 nodePath + scheme 名 keyDigest，无原文。 */
    public record RequirementFailure(String code, String nodePath, String keyDigest) {
    }

    /**
     * security 要求评估失败载荷（含畸形 security 结构）：service 据此产生整文档 FAILED。
     */
    public static final class RequirementRejectException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final RequirementFailure failure;

        public RequirementRejectException(RequirementFailure failure) {
            super(failure.code() + " at " + failure.nodePath());
            this.failure = failure;
        }

        public RequirementFailure failure() {
            return failure;
        }
    }

    /**
     * 提取 components.securitySchemes 的白名单投影：仅 type/name/in/scheme 参与判定。
     * 非对象 scheme 节点按 unsupported 投影，不抛错；未被 requirements 引用的不支持
     * scheme 不构成文档失败（§3.4 拒绝发生在引用处）。
     */
    public Map<String, SchemeProjection> extractSchemes(OpenApiNode resolvedRoot) {
        Map<String, SchemeProjection> schemes = new LinkedHashMap<>();
        OpenApiNode components = resolvedRoot.field("components");
        if (components == null || !components.isObject()) {
            return schemes;
        }
        OpenApiNode container = components.field("securitySchemes");
        if (container == null || !container.isObject()) {
            return schemes;
        }
        for (Map.Entry<String, OpenApiNode> entry : container.fields().entrySet()) {
            schemes.put(entry.getKey(), projection(entry.getKey(), entry.getValue()));
        }
        return schemes;
    }

    /**
     * 评估 security 要求数组（全局或 operation 覆盖）：数组中任一要求引用了不存在或不被
     * 支持的 scheme 即失败（fail closed，不做"存在可用备选即放行"的猜测）。
     * 显式空数组表示无鉴权要求 → null（通过）。
     */
    public RequirementFailure evaluate(OpenApiNode requirements, Map<String, SchemeProjection> schemes,
                                       String baseNodePath) {
        if (requirements == null) {
            return null;
        }
        if (!requirements.isArray()) {
            return new RequirementFailure("OPENAPI_SHAPE_INVALID", baseNodePath, null);
        }
        for (int i = 0; i < requirements.itemCount(); i++) {
            OpenApiNode requirement = requirements.items().get(i);
            String nodePath = baseNodePath + ".security[" + i + "]";
            if (!requirement.isObject()) {
                return new RequirementFailure("OPENAPI_SHAPE_INVALID", nodePath, null);
            }
            for (Map.Entry<String, OpenApiNode> named : requirement.fields().entrySet()) {
                // 已知鉴权结构校验（§3.4）：要求值必须是合法字符串数组，不重做通用 OpenAPI 校验。
                // 诊断只含固定码 + 序数 nodePath + keyDigest，不含原始 scheme 名/值。
                if (!isStringArray(named.getValue())) {
                    return new RequirementFailure("OPENAPI_SHAPE_INVALID", nodePath,
                            OpenApiDigests.sha256Hex(named.getKey()));
                }
                SchemeProjection scheme = schemes.get(named.getKey());
                if (scheme == null || !scheme.supported()) {
                    return new RequirementFailure(CODE_UNSUPPORTED, nodePath,
                            OpenApiDigests.sha256Hex(named.getKey()));
                }
            }
        }
        return null;
    }

    /** 要求值必须为字符串数组（含空数组）；缺值/数字/对象/含非字符串元素均为形状非法。 */
    private static boolean isStringArray(OpenApiNode value) {
        if (value == null || !value.isArray()) {
            return false;
        }
        for (int i = 0; i < value.itemCount(); i++) {
            if (!value.items().get(i).isString()) {
                return false;
            }
        }
        return true;
    }

    private SchemeProjection projection(String schemeKey, OpenApiNode node) {
        String type = stringField(node, "type");
        String name = stringField(node, "name");
        String in = stringField(node, "in");
        String scheme = stringField(node, "scheme");
        return new SchemeProjection(schemeKey, type, name, in, scheme, supported(type, name, in, scheme));
    }

    /**
     * §3.4 支持子集：apiKey+header（必需非空字符串 name）、http+bearer；其余（含非字符串/
     * 未知 type、apiKey name 缺失/非字符串/空串）不支持，不降级 NONE。
     */
    private static boolean supported(String type, String name, String in, String scheme) {
        if ("apiKey".equals(type)) {
            return "header".equals(in) && name != null && !name.isBlank();
        }
        if ("http".equals(type)) {
            return scheme != null && "bearer".equalsIgnoreCase(scheme);
        }
        return false;
    }

    private static String stringField(OpenApiNode node, String key) {
        if (node == null || !node.isObject()) {
            return null;
        }
        OpenApiNode value = node.field(key);
        return value != null && value.isString() ? value.scalarText() : null;
    }
}
