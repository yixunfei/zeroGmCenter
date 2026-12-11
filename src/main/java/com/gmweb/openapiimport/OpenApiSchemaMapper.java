package com.gmweb.openapiimport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 确定性映射候选生成（D06 §3.5）：对传入的行 schema（响应根定位到的行数组元素 object）
 * 树形展开，physical/logical = 指针点路径。映射表：string（date/date-time/byte/binary 规则）、
 * integer、number、boolean、标量 array、object（行内整体 OBJECT，不展开子字段）。
 * fail closed（全部以序数 nodePath + keyDigest 诊断，schema 属性名原文零出现）：oneOf/anyOf
 * （nullable 三种唯一自动接受形式除外）、allOf 冲突、动态 keys、无类型、unsupported format、
 * required+nullable 冲突、递归（类型图环，防御性——$ref 环已在解析阶段拦截）、>200 字段、
 * >16 深度、非法点路径段。required/nullable 按 D06 表输出；同一被映射对象的有效
 * required 取自身与全部 allOf 成员（含嵌套 allOf 链）的并集
 * （H03-OPENAPI-PREVIEW-COMPOSITION-01），成员顺序不影响结果，行内嵌套 OBJECT 不展开
 * 因此不跨对象误带 required。
 * 类完全无状态：所有遍历状态归属单次 map 调用的局部 Walk 上下文，天然线程安全，
 * 同一实例跨请求/跨租户并发调用互不可见（H03-OPENAPI-PREVIEW-ISOLATION-01）。
 * 纯内存结构类，零 IO 零网络零持久化。
 */
public final class OpenApiSchemaMapper {

    /** 稳定错误码（D06 §5.1 映射类）。 */
    public static final String CODE_POLYMORPHIC = "OPENAPI_MAPPING_POLYMORPHIC";
    public static final String CODE_RECURSIVE = "OPENAPI_MAPPING_RECURSIVE";
    public static final String CODE_CONFLICT = "OPENAPI_MAPPING_CONFLICT";
    public static final String CODE_UNTYPED = "OPENAPI_MAPPING_UNTYPED";
    public static final String CODE_UNSUPPORTED_FORMAT = "OPENAPI_MAPPING_UNSUPPORTED_FORMAT";
    public static final String CODE_ARRAY_OF_OBJECTS = "OPENAPI_MAPPING_ARRAY_OF_OBJECTS";
    public static final String CODE_DYNAMIC_KEYS = "OPENAPI_MAPPING_DYNAMIC_KEYS";
    public static final String CODE_NAME_INVALID = "OPENAPI_MAPPING_NAME_INVALID";
    public static final String CODE_NAME_DUP = "OPENAPI_MAPPING_NAME_DUP";
    public static final String CODE_TOO_WIDE = "OPENAPI_MAPPING_TOO_WIDE";
    public static final String CODE_TOO_DEEP = "OPENAPI_MAPPING_TOO_DEEP";
    public static final String CODE_NULLABLE_REQUIRED_CONFLICT = "OPENAPI_MAPPING_NULLABLE_REQUIRED_CONFLICT";

    /** D06 §3.5 fail-closed 限额：展开字段总数与展开深度。 */
    public static final int MAX_FIELDS = 200;
    public static final int MAX_DEPTH = 16;

    /** 与既有分页 record 的 DOT_PATH 同源字符集：单段 [A-Za-z0-9_-]{1,64}，总长 ≤128。 */
    private static final String SEGMENT = "[A-Za-z0-9_-]{1,64}";
    private static final int MAX_PATH_LENGTH = 128;
    private static final int MAX_ENUM_DISPLAY = 20;

    /** 映射拒绝：固定码 + 序数 nodePath + keyDigest（锚定用户自由键时），无原文。 */
    public record MappingFailure(String code, String nodePath, String keyDigest) {
    }

    /** 映射拒绝异常：preview 编排捕获后转 FAILED 诊断分支。 */
    public static final class MappingRejectException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final MappingFailure failure;

        public MappingRejectException(MappingFailure failure) {
            super(failure.code() + " at " + failure.nodePath());
            this.failure = failure;
        }

        public MappingFailure failure() {
            return failure;
        }
    }

    /** 展开产生的映射候选；physical=logical=指针点路径，服务端重算。 */
    public record Candidate(String physical, String logical, String valueType, boolean nullable,
                            List<String> enumValues, Integer enumValueCount) {
    }

    /** nullable 三种唯一自动接受形式解析后的类型视图。 */
    private record Resolved(OpenApiNode schema, boolean nullable, String typeOverride) {
    }

    /**
     * 从行 schema 生成映射候选。schema 非对象（含 null/标量/数组顶层）→ 零候选
     * （确定性：顶层非对象无字段可映射）。拒绝以 {@link MappingRejectException} 抛出。
     * 每次调用独立拥有全部遍历状态（候选与递归栈），绝不跨调用残留。
     */
    public List<Candidate> map(OpenApiNode schema, String baseNodePath) {
        Walk walk = new Walk();
        if (schema != null && schema.isObject()) {
            walk.walkRoot(schema, baseNodePath);
        }
        return walk.snapshot();
    }

    /** 单次 map 调用的全部遍历状态；与任何其他调用（含同实例并发）零共享。 */
    private final class Walk {

        private final List<Candidate> candidates = new ArrayList<>();
        private final Set<OpenApiNode> onStack = Collections.newSetFromMap(new IdentityHashMap<>());

        List<Candidate> snapshot() {
            return new ArrayList<>(candidates);
        }

        void walkRoot(OpenApiNode schema, String baseNodePath) {
            Set<String> effectiveRequired = effectiveRequiredNames(schema);
            walk(schema, "", false, baseNodePath, 1, effectiveRequired);
        }

        private void walk(OpenApiNode schema, String path, boolean required, String nodePath, int depth,
                Set<String> effectiveRequired) {
            if (!onStack.add(schema)) {
                throw reject(new MappingFailure(CODE_RECURSIVE, nodePath, keyDigestOfPath(path)));
            }
            try {
                if (depth > MAX_DEPTH) {
                    throw reject(new MappingFailure(CODE_TOO_DEEP, nodePath, keyDigestOfPath(path)));
                }
                Resolved resolved = resolveNullable(schema, nodePath, path);
                if (required && resolved.nullable()) {
                    throw reject(new MappingFailure(CODE_NULLABLE_REQUIRED_CONFLICT, nodePath, keyDigestOfPath(path)));
                }
                dispatch(resolved, path, nodePath, depth, effectiveRequired);
                if (candidates.size() > MAX_FIELDS) {
                    throw reject(new MappingFailure(CODE_TOO_WIDE, nodePath, keyDigestOfPath(path)));
                }
            } finally {
                onStack.remove(schema);
            }
        }

        private void dispatch(Resolved resolved, String path, String nodePath, int depth,
                Set<String> effectiveRequired) {
            OpenApiNode schema = resolved.schema();
            String type = resolved.typeOverride() != null ? resolved.typeOverride() : stringType(schema);
            switch (type == null ? "" : type) {
                case "string" -> mapString(schema, path, resolved.nullable(), nodePath);
                case "integer" -> addCandidate(schema, path, "INTEGER", resolved.nullable(), nodePath);
                case "number" -> addCandidate(schema, path, "DECIMAL", resolved.nullable(), nodePath);
                case "boolean" -> addCandidate(schema, path, "BOOLEAN", resolved.nullable(), nodePath);
                case "array" -> mapArray(schema, path, resolved.nullable(), nodePath);
                case "object" -> mapObject(schema, path, resolved.nullable(), nodePath, depth, effectiveRequired);
                default -> {
                    // 无 type 且结构不可判定（无 properties/allOf）→ UNTYPED，不静默猜测
                    if (isObjectLike(schema)) {
                        mapObject(schema, path, resolved.nullable(), nodePath, depth, effectiveRequired);
                    } else {
                        throw reject(new MappingFailure(CODE_UNTYPED, nodePath, keyDigestOfPath(path)));
                    }
                }
            }
        }

        private void mapString(OpenApiNode schema, String path, boolean nullable, String nodePath) {
            String format = stringField(schema, "format");
            String valueType = switch (format == null ? "" : format) {
                case "date" -> "DATE";
                case "date-time" -> "DATETIME";
                case "byte", "binary" -> throw reject(new MappingFailure(
                        CODE_UNSUPPORTED_FORMAT, nodePath, keyDigestOfPath(path)));
                default -> "STRING"; // 无/未知 format（含 password）→ STRING
            };
            addCandidate(schema, path, valueType, nullable, nodePath);
        }

        private void mapArray(OpenApiNode schema, String path, boolean nullable, String nodePath) {
            OpenApiNode items = schema.field("items");
            String itemsNodePath = nodePath + ".items";
            if (items == null || !items.isObject()) {
                throw reject(new MappingFailure(CODE_UNTYPED, itemsNodePath, null));
            }
            Resolved element = resolveNullable(items, itemsNodePath, null);
            String elementType = effectiveType(element);
            if ("object".equals(elementType)) {
                throw reject(new MappingFailure(CODE_ARRAY_OF_OBJECTS, itemsNodePath, null));
            }
            if (elementType == null) {
                throw reject(new MappingFailure(CODE_UNTYPED, itemsNodePath, null));
            }
            if ("string".equals(elementType)) {
                String format = stringField(element.schema(), "format");
                if ("byte".equals(format) || "binary".equals(format)) {
                    throw reject(new MappingFailure(CODE_UNSUPPORTED_FORMAT, itemsNodePath, null));
                }
            }
            addCandidate(schema, path, "ARRAY", nullable, nodePath); // 标量（或嵌套标量数组）元素
        }

        /**
         * 行 schema 顶层（path 为空）展开 properties/allOf 生成行字段，属性 nullable 判定
         * 统一使用该对象的有效 required 集（自身 + 全部 allOf 成员的并集，
         * H03-OPENAPI-PREVIEW-COMPOSITION-01）；行内 object 字段（path 非空）整体映射
         * OBJECT，不展开其子字段（H03-OPENAPI-PREVIEW-ROWS-01），required 不跨对象误带。
         */
        private void mapObject(OpenApiNode schema, String path, boolean nullable, String nodePath, int depth,
                Set<String> effectiveRequired) {
            OpenApiNode additional = schema.field("additionalProperties");
            if (additional != null && additional.isObject()) {
                throw reject(new MappingFailure(CODE_DYNAMIC_KEYS, nodePath, null)); // map 语义
            }
            if (!path.isEmpty()) {
                // 行内 object 字段：整体作为 JSON OBJECT 值，子字段不进入行映射值域
                addCandidate(schema, path, "OBJECT", nullable, nodePath);
                return;
            }
            boolean expanded = false;
            OpenApiNode properties = schema.field("properties");
            if (properties != null && properties.isObject() && properties.fieldCount() > 0) {
                expanded = true;
                walkProperties(properties, path, nodePath, depth, effectiveRequired);
            }
            OpenApiNode allOf = schema.field("allOf");
            if (allOf != null && allOf.isArray() && allOf.itemCount() > 0) {
                expanded = true;
                walkAllOf(allOf, path, nodePath, depth, effectiveRequired);
            }
            // 顶层自由 object（无 properties/allOf）无字段可映射 → 零候选（缺口面承接）
            if (!expanded) {
                return;
            }
        }

        private void walkProperties(OpenApiNode properties, String path, String nodePath, int depth,
                Set<String> effectiveRequired) {
            int index = 0;
            for (Map.Entry<String, OpenApiNode> entry : properties.fields().entrySet()) {
                String name = entry.getKey();
                String childNodePath = nodePath + ".properties[" + index + "]";
                validateSegment(name, path, childNodePath); // 非法属性名 fail closed（原文零出现）
                String childPath = path.isEmpty() ? name : path + "." + name;
                walk(entry.getValue(), childPath, effectiveRequired.contains(name), childNodePath, depth + 1,
                        effectiveRequired);
                index++;
            }
        }

        private void walkAllOf(OpenApiNode allOf, String path, String nodePath, int depth,
                Set<String> effectiveRequired) {
            for (int i = 0; i < allOf.itemCount(); i++) {
                OpenApiNode member = allOf.items().get(i);
                if (member == null || !member.isObject()) {
                    throw reject(new MappingFailure(CODE_UNTYPED, nodePath + ".allOf[" + i + "]", null));
                }
                walk(member, path, false, nodePath + ".allOf[" + i + "]", depth + 1, effectiveRequired);
            }
        }

        // ---- nullable 三种唯一自动接受形式与类型解析 ----

        /**
         * nullable 三种唯一自动接受形式（D06 §3.5）：3.0 sibling nullable:true、3.1 type 数组
         * 恰含一个非 null 成员、"null"、3.1 anyOf 恰两成员且其一为 {type:"null"}。其余
         * oneOf/anyOf → POLYMORPHIC；type 数组多个非 null 成员 → POLYMORPHIC。
         */
        private Resolved resolveNullable(OpenApiNode schema, String nodePath, String path) {
            OpenApiNode oneOf = schema.field("oneOf");
            if (oneOf != null && oneOf.isArray() && oneOf.itemCount() > 0) {
                throw reject(new MappingFailure(CODE_POLYMORPHIC, nodePath, keyDigestOfPath(path)));
            }
            OpenApiNode anyOf = schema.field("anyOf");
            if (anyOf != null && anyOf.isArray() && anyOf.itemCount() > 0) {
                if (anyOf.itemCount() == 2) {
                    int nullIndex = isNullType(anyOf.items().get(0)) ? 0
                            : isNullType(anyOf.items().get(1)) ? 1 : -1;
                    if (nullIndex >= 0) {
                        OpenApiNode base = anyOf.items().get(1 - nullIndex);
                        if (base != null && base.isObject()
                                && base.field("oneOf") == null && base.field("anyOf") == null) {
                            return new Resolved(base, true, effectiveTypeOf(base));
                        }
                    }
                }
                throw reject(new MappingFailure(CODE_POLYMORPHIC, nodePath, keyDigestOfPath(path)));
            }
            OpenApiNode type = schema.field("type");
            if (type != null && type.isArray()) { // 3.1 type 数组
                List<String> nonNull = new ArrayList<>();
                boolean hasNull = false;
                for (int i = 0; i < type.itemCount(); i++) {
                    OpenApiNode member = type.items().get(i);
                    if (member.isString() && "null".equals(member.scalarText())) {
                        hasNull = true;
                    } else if (member.isString()) {
                        nonNull.add(member.scalarText());
                    } else {
                        throw reject(new MappingFailure(CODE_UNTYPED, nodePath, keyDigestOfPath(path)));
                    }
                }
                if (nonNull.size() == 1) {
                    return new Resolved(schema, hasNull, nonNull.get(0));
                }
                throw reject(new MappingFailure(CODE_POLYMORPHIC, nodePath, keyDigestOfPath(path)));
            }
            boolean nullable = isTrue(schema.field("nullable"));
            return new Resolved(schema, nullable, null);
        }

        private String effectiveType(Resolved resolved) {
            if (resolved.typeOverride() != null) {
                return resolved.typeOverride();
            }
            String type = stringType(resolved.schema());
            if (type == null && isObjectLike(resolved.schema())) {
                return "object";
            }
            return type;
        }

        // ---- 候选构造、命名与 enum ----

        private void addCandidate(OpenApiNode schema, String path, String valueType, boolean nullable,
                                  String nodePath) {
            if (path.isEmpty()) {
                return; // 顶层 schema 本身不是可映射字段：字段只来自其 properties（确定性）
            }
            for (Candidate existing : candidates) {
                if (existing.physical().equals(path)) {
                    if (existing.valueType().equals(valueType) && existing.nullable() == nullable) {
                        return; // allOf 合并同名字段同型：保留一次
                    }
                    throw reject(new MappingFailure(CODE_CONFLICT, nodePath, keyDigestOfPath(path)));
                }
            }
            List<String> enumValues = null;
            Integer enumCount = null;
            OpenApiNode enumNode = schema.field("enum");
            if (enumNode != null && enumNode.isArray()) {
                enumCount = enumNode.itemCount();
                if (enumCount <= MAX_ENUM_DISPLAY && allScalar(enumNode)) {
                    enumValues = new ArrayList<>();
                    for (int i = 0; i < enumNode.itemCount(); i++) {
                        enumValues.add(enumNode.items().get(i).scalarText());
                    }
                }
            }
            candidates.add(new Candidate(path, path, valueType, nullable, enumValues, enumCount));
        }

        /** 点路径段校验：单段 [A-Za-z0-9_-]{1,64}、总长 ≤128；非法 → NAME_INVALID（原文零出现）。 */
        private static void validateSegment(String name, String path, String nodePath) {
            int totalLength = path.isEmpty() ? name.length() : path.length() + 1 + name.length();
            if (!name.matches(SEGMENT) || totalLength > MAX_PATH_LENGTH) {
                throw reject(new MappingFailure(CODE_NAME_INVALID, nodePath, OpenApiDigests.sha256Hex(name)));
            }
        }
    }

    // ---- 静态只读辅助（无状态） ----

    private static boolean isNullType(OpenApiNode member) {
        if (member == null || !member.isObject()) {
            return false;
        }
        OpenApiNode type = member.field("type");
        return type != null && type.isString() && "null".equals(type.scalarText());
    }

    private static boolean isTrue(OpenApiNode node) {
        return node != null && node.kind() == OpenApiNode.Kind.BOOLEAN && "true".equals(node.scalarText());
    }

    private static String stringType(OpenApiNode schema) {
        OpenApiNode type = schema.field("type");
        return type != null && type.isString() ? type.scalarText() : null;
    }

    /** 结构可判定性：properties/allOf 存在即 object（确定性结构信号，非猜测）。 */
    private static boolean isObjectLike(OpenApiNode schema) {
        OpenApiNode properties = schema.field("properties");
        boolean hasProperties = properties != null && properties.isObject() && properties.fieldCount() > 0;
        OpenApiNode allOf = schema.field("allOf");
        boolean hasAllOf = allOf != null && allOf.isArray() && allOf.itemCount() > 0;
        return hasProperties || hasAllOf;
    }

    private static String effectiveTypeOf(OpenApiNode schema) {
        String type = stringType(schema);
        if (type == null && isObjectLike(schema)) {
            return "object";
        }
        return type;
    }

    private static boolean allScalar(OpenApiNode enumNode) {
        for (int i = 0; i < enumNode.itemCount(); i++) {
            OpenApiNode.Kind kind = enumNode.items().get(i).kind();
            if (kind != OpenApiNode.Kind.STRING && kind != OpenApiNode.Kind.NUMBER
                    && kind != OpenApiNode.Kind.BOOLEAN) {
                return false;
            }
        }
        return true;
    }

    private static Set<String> requiredNames(OpenApiNode schema) {
        OpenApiNode required = schema.field("required");
        Set<String> names = new HashSet<>();
        if (required != null && required.isArray()) {
            for (int i = 0; i < required.itemCount(); i++) {
                OpenApiNode name = required.items().get(i);
                if (name.isString()) {
                    names.add(name.scalarText());
                }
            }
        }
        return names;
    }

    /**
     * 有效 required 集（H03-OPENAPI-PREVIEW-COMPOSITION-01）：被映射对象自身 required 与
     * 全部 allOf 成员（递归含嵌套 allOf 链）required 的并集；oneOf/anyOf 不参与（其余多态
     * 一律拒绝）。以恒等集合防环，环本身由 walk 的 RECURSIVE 门禁拒绝。与成员声明顺序无关。
     */
    private static Set<String> effectiveRequiredNames(OpenApiNode schema) {
        Set<String> names = new HashSet<>();
        collectRequiredNames(schema, names, Collections.newSetFromMap(new IdentityHashMap<>()));
        return names;
    }

    private static void collectRequiredNames(OpenApiNode schema, Set<String> names, Set<OpenApiNode> visited) {
        if (schema == null || !schema.isObject() || !visited.add(schema)) {
            return;
        }
        names.addAll(requiredNames(schema));
        OpenApiNode allOf = schema.field("allOf");
        if (allOf != null && allOf.isArray()) {
            for (int i = 0; i < allOf.itemCount(); i++) {
                collectRequiredNames(allOf.items().get(i), names, visited);
            }
        }
    }

    private static String stringField(OpenApiNode node, String key) {
        OpenApiNode value = node.field(key);
        return value != null && value.isString() ? value.scalarText() : null;
    }

    /** 属性名 keyDigest：取点路径末段原文的 SHA-256（keyDigest 语义 = SHA-256(键原文)）。 */
    private static String keyDigestOfPath(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        int dot = path.lastIndexOf('.');
        return OpenApiDigests.sha256Hex(dot >= 0 ? path.substring(dot + 1) : path);
    }

    private static MappingRejectException reject(MappingFailure failure) {
        return new MappingRejectException(failure);
    }
}
