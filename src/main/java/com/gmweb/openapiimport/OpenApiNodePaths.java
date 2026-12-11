package com.gmweb.openapiimport;

import java.util.List;

/**
 * 序数 nodePath 构造（§9.1 规则 2）：固定语法段以字面量连接，用户自由键与数组元素
 * 一律以文档序 [n] 表示。walk 组件在遍历时维护已格式化段列表。
 */
public final class OpenApiNodePaths {

    private OpenApiNodePaths() {
    }

    /** 将遍历栈（已格式化段）连接为 nodePath 字符串。 */
    public static String join(List<String> segments) {
        StringBuilder sb = new StringBuilder();
        for (String segment : segments) {
            boolean ordinal = segment.startsWith("[");
            if (sb.length() > 0 && !ordinal) {
                sb.append('.');
            }
            sb.append(segment);
        }
        return sb.length() == 0 ? "document" : sb.toString();
    }

    /** 对象键段：固定语法段用字面量，其余（用户自由键）用序数。 */
    public static String keySegment(String key, int entryIndex) {
        if (OpenApiSyntax.FIXED_SEGMENTS.contains(key)) {
            return key;
        }
        return "[" + entryIndex + "]";
    }

    /** 数组元素段。 */
    public static String indexSegment(int index) {
        return "[" + index + "]";
    }
}
