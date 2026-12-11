package com.gmweb.openapiimport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 未知字段统一收集（§3.1 单一策略）：键处置由 {@link OpenApiFieldPolicy} 的结构角色
 * 统一判定——非固定键且不在用户命名容器（paths 条目、components 六类成员、schema 属性名、
 * security 需求 scheme 名、headers 名、媒体类型键、状态码键）内（含 x- 扩展）忽略并计数，
 * 名称清单 ≤100 条、超出仅计数。其子树值永不进入对外载体。
 * 与 Resolver 的视图过滤共用同一规则源（CORE-UNKNOWN-01）。
 */
final class OpenApiUnknownFieldCollector {

    private static final int MAX_NAMES = 100;

    private final List<String> names = new ArrayList<>();
    private int count;

    void collect(OpenApiNode root) {
        collect(root, OpenApiFieldPolicy.Role.DOCUMENT);
    }

    private void collect(OpenApiNode node, OpenApiFieldPolicy.Role role) {
        if (node.isObject()) {
            for (Map.Entry<String, OpenApiNode> entry : node.fields().entrySet()) {
                String key = entry.getKey();
                if (OpenApiFieldPolicy.disposition(role, key) == OpenApiFieldPolicy.Disposition.IGNORED) {
                    count++;
                    if (names.size() < MAX_NAMES) {
                        names.add(key);
                    }
                }
                collect(entry.getValue(), OpenApiFieldPolicy.childRole(role, key));
            }
        } else if (node.isArray()) {
            for (OpenApiNode item : node.items()) {
                collect(item, role);
            }
        }
    }

    int count() {
        return count;
    }

    List<String> namesCapped() {
        return new ArrayList<>(names);
    }
}
