package com.gmweb.openapiimport;

/**
 * 统一结构角色策略（CORE-UNKNOWN-01 / CORE-REF-USE-01 的唯一规则源）：
 * 按父结构角色决定键的处置（固定语法段 / 用户命名标识 / 忽略并计数）与子节点角色，
 * 并给出该角色位置允许的 $ref 目标容器（D06 §3.2 六类用途表）。
 * Resolver 的视图过滤、未知字段计数、operation 索引过滤与 ref 用途校验共用同一套规则，
 * 不存在第二套键判定表述。
 */
final class OpenApiFieldPolicy {

    /** 文档结构角色：由父角色 + 键名推导；数组元素继承数组节点的角色。 */
    enum Role {
        DOCUMENT, GENERIC,
        PATHS, PATH_ITEM, OPERATION, OPERATION_RESPONSES, RESPONSE,
        CONTENT, MEDIA_TYPE, HEADERS, HEADER,
        COMPONENTS, SCHEMAS, COMPONENT_PARAMETERS, COMPONENT_RESPONSES,
        REQUEST_BODIES, SECURITY_SCHEMES,
        SCHEMA, SCHEMA_PROPERTIES, PARAMETER, REQUEST_BODY, SECURITY_SCHEME, SECURITY_NEEDS
    }

    /** 键处置：固定语法段（保留）/ 用户命名标识（保留且不计未知）/ 忽略并计数。 */
    enum Disposition { FIXED, USER_NAMED, IGNORED }

    private OpenApiFieldPolicy() {
    }

    /**
     * 子节点角色。数组节点取其元素的角色（数组本身不产生键处置）；
     * 用户命名映射（paths/properties/components 六类成员/security 需求/headers）的
     * 子角色由容器含义决定，与键名是否含 "/" 无关。
     */
    static Role childRole(Role role, String key) {
        switch (role) {
            case DOCUMENT:
                if (key.equals("paths")) {
                    return Role.PATHS;
                }
                if (key.equals("components")) {
                    return Role.COMPONENTS;
                }
                if (key.equals("security")) {
                    return Role.SECURITY_NEEDS;
                }
                return Role.GENERIC;
            case COMPONENTS:
                switch (key) {
                    case "schemas":
                        return Role.SCHEMAS;
                    case "parameters":
                        return Role.COMPONENT_PARAMETERS;
                    case "responses":
                        return Role.COMPONENT_RESPONSES;
                    case "requestBodies":
                        return Role.REQUEST_BODIES;
                    case "securitySchemes":
                        return Role.SECURITY_SCHEMES;
                    default:
                        return Role.GENERIC;
                }
            case SCHEMAS:
                return Role.SCHEMA;
            case COMPONENT_PARAMETERS:
                return Role.PARAMETER;
            case COMPONENT_RESPONSES:
                return Role.RESPONSE;
            case REQUEST_BODIES:
                return Role.REQUEST_BODY;
            case SECURITY_SCHEMES:
                return Role.SECURITY_SCHEME;
            case PATHS:
                return Role.PATH_ITEM;
            case PATH_ITEM:
                if (OpenApiSyntax.isHttpMethod(key)) {
                    return Role.OPERATION;
                }
                if (key.equals("parameters")) {
                    return Role.PARAMETER;
                }
                if (key.equals("security")) {
                    return Role.SECURITY_NEEDS;
                }
                return Role.GENERIC;
            case OPERATION:
                if (key.equals("parameters")) {
                    return Role.PARAMETER;
                }
                if (key.equals("requestBody")) {
                    return Role.REQUEST_BODY;
                }
                if (key.equals("responses")) {
                    return Role.OPERATION_RESPONSES;
                }
                if (key.equals("security")) {
                    return Role.SECURITY_NEEDS;
                }
                return Role.GENERIC;
            case OPERATION_RESPONSES:
                return Role.RESPONSE;
            case RESPONSE:
                if (key.equals("content")) {
                    return Role.CONTENT;
                }
                if (key.equals("headers")) {
                    return Role.HEADERS;
                }
                return Role.GENERIC;
            case CONTENT:
                return Role.MEDIA_TYPE;
            case MEDIA_TYPE:
                return key.equals("schema") ? Role.SCHEMA : Role.GENERIC;
            case HEADERS:
                return Role.HEADER;
            case HEADER:
                return key.equals("schema") ? Role.SCHEMA : Role.GENERIC;
            case SCHEMA:
                switch (key) {
                    case "properties":
                        return Role.SCHEMA_PROPERTIES;
                    case "items":
                    case "additionalProperties":
                    case "schema":
                    case "allOf":
                    case "anyOf":
                    case "oneOf":
                        return Role.SCHEMA;
                    case "content":
                        return Role.CONTENT;
                    default:
                        return Role.GENERIC;
                }
            case SCHEMA_PROPERTIES:
                return Role.SCHEMA;
            case PARAMETER:
                if (key.equals("schema")) {
                    return Role.SCHEMA;
                }
                if (key.equals("content")) {
                    return Role.CONTENT;
                }
                return Role.GENERIC;
            case REQUEST_BODY:
                return key.equals("content") ? Role.CONTENT : Role.GENERIC;
            default:
                return Role.GENERIC;
        }
    }

    /**
     * 键处置。规则：
     * components 角色只保留六类白名单容器（schemas/parameters/responses/requestBodies/
     * securitySchemes），其余键——包括 examples 等固定词法段与 x-* 容器——整体忽略并计数，
     * 其子树不进入解析视图（CORE-UNKNOWN-02 唯一规则源，先于固定段判定）；
     * paths 角色只把以 "/" 开始的键作为路径条目（由当前位置判定，非全局字符启发式，
     * 也不含执行期路径合法性规则），其余键——固定词、任意其他键与 x- 扩展——统一忽略并
     * 计数（CORE-UNKNOWN-03 唯一口径，视图/限额/索引共享）；
     * x- 扩展在其键为文档作者命名的字典角色（schema 属性、五个组件成员、security 需求
     * scheme 名、headers 名）内是合法用户标识，不因前缀删除（CORE-UNKNOWN-01），
     * 其余位置的 x- 扩展仍忽略并计数；
     * 固定语法段保留；媒体类型键在 content 映射内保留；operation responses 的状态码键保留；
     * 其余非固定键仅在用户命名字典角色内保留，否则忽略并计数。
     */
    static Disposition disposition(Role role, String key) {
        if (role == Role.COMPONENTS) {
            return OpenApiSyntax.ALLOWED_COMPONENT_CONTAINERS.contains(key)
                    ? Disposition.USER_NAMED : Disposition.IGNORED;
        }
        if (role == Role.PATHS) {
            return key.startsWith("/") ? Disposition.USER_NAMED : Disposition.IGNORED;
        }
        if (OpenApiSyntax.isExtension(key)) {
            return isUserNamedDictionary(role) ? Disposition.USER_NAMED : Disposition.IGNORED;
        }
        if (OpenApiSyntax.FIXED_SEGMENTS.contains(key)) {
            return Disposition.FIXED;
        }
        return switch (role) {
            case CONTENT -> Disposition.FIXED; // 媒体类型键
            case OPERATION_RESPONSES ->
                    OpenApiSyntax.isResponseStatusCode(key) ? Disposition.FIXED : Disposition.IGNORED;
            default -> isUserNamedDictionary(role) ? Disposition.USER_NAMED : Disposition.IGNORED;
        };
    }

    /** 直接子键为文档作者命名的字典角色：这些位置的 x- 键是合法用户标识，不是结构扩展。 */
    private static boolean isUserNamedDictionary(Role role) {
        return switch (role) {
            case SCHEMA_PROPERTIES, SCHEMAS, COMPONENT_PARAMETERS, COMPONENT_RESPONSES,
                    REQUEST_BODIES, SECURITY_SCHEMES, HEADERS, SECURITY_NEEDS -> true;
            default -> false;
        };
    }

    /**
     * 该角色位置按六类用途表允许的 $ref 目标容器；null 表示该位置不允许出现 $ref
     * （fail closed，产生安全拒绝）。
     */
    static String allowedRefContainer(Role role) {
        return switch (role) {
            case SCHEMA -> "schemas";
            case PARAMETER -> "parameters";
            case RESPONSE -> "responses";
            case REQUEST_BODY -> "requestBodies";
            case SECURITY_SCHEME -> "securitySchemes";
            case PATH_ITEM -> "paths";
            default -> null;
        };
    }
}
