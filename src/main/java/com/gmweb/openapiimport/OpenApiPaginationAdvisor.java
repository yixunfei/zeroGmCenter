package com.gmweb.openapiimport;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 分页建议（D06 §3.6）：仅基于 operation.parameters 与 200 响应 schema 产生高亮候选，
 * 不自动落值、不自动登记任何槽位。参数启发式：page/pageNo/pageNumber、offset、
 * limit/pageSize/perPage、cursor/nextToken/next_cursor。响应字段候选：数组属性 → items、
 * 布尔属性 → hasNext、字符串属性 → cursor/pageEcho/offsetEcho；多候选全部列出供人工
 * 单选。纯内存结构类，零 IO 零网络；永不成为终止或下一请求依据。
 */
public final class OpenApiPaginationAdvisor {

    /** 参数启发式 kind ∈ page/offset/limit/cursor；字段 kind ∈ items/hasNext/cursor/pageEcho/offsetEcho。 */
    public record Hints(List<OpenApiPreviewContract.ParamHint> paramCandidates,
                        List<OpenApiPreviewContract.FieldHint> responseFieldCandidates) {
    }

    private static final int MAX_HINTS = 200;
    private static final int MAX_DEPTH = 16;

    /** 与行数组定位同源（H03-OPENAPI-PREVIEW-ROWS-01）：DOT_PATH 单段字符集与总长上界。 */
    private static final String DOT_SEGMENT = "[A-Za-z0-9_-]{1,64}";
    private static final int MAX_DOT_PATH_LENGTH = 128;

    public Hints advise(OpenApiNode operation, OpenApiNode responseSchema) {
        return new Hints(paramCandidates(operation), fieldCandidates(responseSchema));
    }

    /** operation.parameters 命中启发式的候选；仅记录 name/in/kind，值永不提取。 */
    private List<OpenApiPreviewContract.ParamHint> paramCandidates(OpenApiNode operation) {
        List<OpenApiPreviewContract.ParamHint> hints = new ArrayList<>();
        if (operation == null || !operation.isObject()) {
            return hints;
        }
        OpenApiNode parameters = operation.field("parameters");
        if (parameters == null || !parameters.isArray()) {
            return hints;
        }
        for (int i = 0; i < parameters.itemCount() && hints.size() < MAX_HINTS; i++) {
            OpenApiNode parameter = parameters.items().get(i);
            if (parameter == null || !parameter.isObject()) {
                continue;
            }
            OpenApiNode name = parameter.field("name");
            if (name == null || !name.isString()) {
                continue;
            }
            String kind = parameterKind(name.scalarText().toLowerCase(Locale.ROOT));
            if (kind == null) {
                continue;
            }
            OpenApiNode in = parameter.field("in");
            hints.add(new OpenApiPreviewContract.ParamHint(name.scalarText(),
                    in != null && in.isString() ? in.scalarText() : null, kind));
        }
        return hints;
    }

    private static String parameterKind(String lowerName) {
        if (lowerName.equals("page") || lowerName.equals("pageno") || lowerName.equals("pagenumber")) {
            return "page";
        }
        if (lowerName.equals("offset")) {
            return "offset";
        }
        if (lowerName.equals("limit") || lowerName.equals("pagesize") || lowerName.equals("perpage")) {
            return "limit";
        }
        if (lowerName.equals("cursor") || lowerName.equals("nexttoken") || lowerName.equals("next_cursor")) {
            return "cursor";
        }
        return null;
    }

    /** 200 响应 schema 属性候选：确定遍历（嵌套对象展开为点路径），有界不拒绝。 */
    private List<OpenApiPreviewContract.FieldHint> fieldCandidates(OpenApiNode schema) {
        List<OpenApiPreviewContract.FieldHint> hints = new ArrayList<>();
        if (schema != null && schema.isObject()) {
            walkFields(schema, "", hints, 1);
        }
        return hints;
    }

    private void walkFields(OpenApiNode schema, String path,
                            List<OpenApiPreviewContract.FieldHint> hints, int depth) {
        if (depth > MAX_DEPTH || hints.size() >= MAX_HINTS) {
            return; // 建议遍历有界即止：限额诊断归 OpenApiSchemaMapper，不在此重复拒绝
        }
        OpenApiNode properties = schema.field("properties");
        if (properties == null || !properties.isObject()) {
            return;
        }
        for (Map.Entry<String, OpenApiNode> entry : properties.fields().entrySet()) {
            if (hints.size() >= MAX_HINTS) {
                return;
            }
            String name = entry.getKey();
            String dotPath = path.isEmpty() ? name : path + "." + name;
            OpenApiNode property = entry.getValue();
            if (property == null || !property.isObject() || !isAddressableDotPath(name, path)) {
                continue; // 不可寻址键（如含点字面键）不伪装成嵌套位置（ROWS-01 同源规则）
            }
            String type = effectiveType(property);
            if ("array".equals(type)) {
                hints.add(new OpenApiPreviewContract.FieldHint(dotPath, "items"));
            } else if ("boolean".equals(type)) {
                hints.add(new OpenApiPreviewContract.FieldHint(dotPath, "hasNext"));
            } else if ("string".equals(type)) {
                // 字符串属性三种用途全部列出，多候选人工单选（§3.6）
                hints.add(new OpenApiPreviewContract.FieldHint(dotPath, "cursor"));
                hints.add(new OpenApiPreviewContract.FieldHint(dotPath, "pageEcho"));
                hints.add(new OpenApiPreviewContract.FieldHint(dotPath, "offsetEcho"));
            } else if ("object".equals(type)) {
                walkFields(property, dotPath, hints, depth + 1); // 嵌套对象展开为点路径候选
            }
        }
    }

    /** DOT_PATH 可寻址性（与 OpenApiImportService.collectRowArrays 同源）：单段字符集 + 总长 ≤128。 */
    private static boolean isAddressableDotPath(String name, String path) {
        if (!name.matches(DOT_SEGMENT)) {
            return false;
        }
        int total = path.isEmpty() ? name.length() : path.length() + 1 + name.length();
        return total <= MAX_DOT_PATH_LENGTH;
    }

    /** 只读类型判定（不抛拒绝）：oneOf/anyOf/allOf/动态 keys 不参与建议，返回 null 跳过。 */
    private static String effectiveType(OpenApiNode property) {
        if (property.field("oneOf") != null || property.field("anyOf") != null
                || property.field("allOf") != null) {
            return null;
        }
        OpenApiNode type = property.field("type");
        if (type == null || !type.isString()) {
            return null;
        }
        if ("object".equals(type.scalarText())) {
            OpenApiNode additional = property.field("additionalProperties");
            if (additional != null && additional.isObject()) {
                return null; // 动态 keys 不是人工可选字段
            }
            return "object";
        }
        if ("array".equals(type.scalarText())) {
            return property.field("items") != null ? "array" : null;
        }
        return type.scalarText();
    }
}
