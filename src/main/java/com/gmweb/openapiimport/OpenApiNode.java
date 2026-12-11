package com.gmweb.openapiimport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 受限内存文档树节点：不可变结构 + 起始行号。标量保留原始文本（不解释数值精度）。
 * 用户自由键与原始 operation 文本仅存在于内部结构中，不进入任何对外载体。
 */
public final class OpenApiNode {

    public enum Kind { OBJECT, ARRAY, STRING, NUMBER, BOOLEAN, NULL }

    private final Kind kind;
    private final int line;
    private final Map<String, OpenApiNode> fields;
    private final List<OpenApiNode> items;
    private final String scalarText;

    private OpenApiNode(Kind kind, int line, Map<String, OpenApiNode> fields,
                        List<OpenApiNode> items, String scalarText) {
        this.kind = kind;
        this.line = line;
        this.fields = fields;
        this.items = items;
        this.scalarText = scalarText;
    }

    public static OpenApiNode object(int line, Map<String, OpenApiNode> fields) {
        return new OpenApiNode(Kind.OBJECT, line, Collections.unmodifiableMap(new LinkedHashMap<>(fields)), null, null);
    }

    public static OpenApiNode array(int line, List<OpenApiNode> items) {
        return new OpenApiNode(Kind.ARRAY, line, null, Collections.unmodifiableList(new ArrayList<>(items)), null);
    }

    public static OpenApiNode string(int line, String value) {
        return new OpenApiNode(Kind.STRING, line, null, null, value);
    }

    public static OpenApiNode number(int line, String rawText) {
        return new OpenApiNode(Kind.NUMBER, line, null, null, rawText);
    }

    public static OpenApiNode bool(int line, String rawText) {
        return new OpenApiNode(Kind.BOOLEAN, line, null, null, rawText);
    }

    public static OpenApiNode nullNode(int line) {
        return new OpenApiNode(Kind.NULL, line, null, null, null);
    }

    public Kind kind() {
        return kind;
    }

    public int line() {
        return line;
    }

    public boolean isObject() {
        return kind == Kind.OBJECT;
    }

    public boolean isArray() {
        return kind == Kind.ARRAY;
    }

    public boolean isString() {
        return kind == Kind.STRING;
    }

    public Map<String, OpenApiNode> fields() {
        if (kind != Kind.OBJECT) {
            throw new IllegalStateException("node is not an object");
        }
        return fields;
    }

    public List<OpenApiNode> items() {
        if (kind != Kind.ARRAY) {
            throw new IllegalStateException("node is not an array");
        }
        return items;
    }

    public OpenApiNode field(String key) {
        return kind == Kind.OBJECT ? fields.get(key) : null;
    }

    public int fieldCount() {
        return kind == Kind.OBJECT ? fields.size() : 0;
    }

    public int itemCount() {
        return kind == Kind.ARRAY ? items.size() : 0;
    }

    /** 标量原始文本（NUMBER/BOOLEAN 为字面量，STRING 为内容，NULL 为 null）。 */
    public String scalarText() {
        return kind == Kind.STRING || kind == Kind.NUMBER || kind == Kind.BOOLEAN ? scalarText : null;
    }

    /** 安全表示：仅结构与行号，不含标量内容。 */
    @Override
    public String toString() {
        return "OpenApiNode{kind=" + kind + ", line=" + line + "}";
    }
}
