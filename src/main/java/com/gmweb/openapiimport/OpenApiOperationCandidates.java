package com.gmweb.openapiimport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * GET 候选投影（D06 §3.3/§6.2）：仅 GET 进候选；operation 级 security 引用被拒 scheme
 * → 该项不可选并给固定码 blockReasons（序数 nodePath）；path 模板参数未提供固定字面值
 * → OPENAPI_OPERATION_PATH_PARAM_MISSING 不可选（人工填写留 preview）。非 GET 不进候选，
 * 文档级计数由 index 承载，本类不重复计数。
 */
public final class OpenApiOperationCandidates {

    private static final Pattern PATH_TEMPLATE = Pattern.compile("\\{[^{}]*}");

    private OpenApiOperationCandidates() {
    }

    public static List<OpenApiParseContract.OpenApiOperationCandidate> build(
            OpenApiOperationIndex index, OpenApiNode resolvedRoot,
            Map<String, OpenApiAuthMapper.SchemeProjection> schemes, OpenApiAuthMapper auth) {
        List<OpenApiParseContract.OpenApiOperationCandidate> candidates = new ArrayList<>();
        for (OpenApiOperationIndex.OperationEntry entry : index.entries()) {
            if (!"GET".equals(entry.method())) {
                continue;
            }
            candidates.add(candidate(entry, resolvedRoot, schemes, auth));
        }
        return candidates;
    }

    private static OpenApiParseContract.OpenApiOperationCandidate candidate(
            OpenApiOperationIndex.OperationEntry entry, OpenApiNode resolvedRoot,
            Map<String, OpenApiAuthMapper.SchemeProjection> schemes, OpenApiAuthMapper auth) {
        List<OpenApiParseContract.OperationBlockReason> reasons = new ArrayList<>();
        OpenApiNode requirements = effectiveRequirements(entry.node(), resolvedRoot);
        OpenApiAuthMapper.RequirementFailure failure = auth.evaluate(requirements, schemes, entry.nodePath());
        if (failure != null) {
            reasons.add(new OpenApiParseContract.OperationBlockReason(failure.code(), failure.nodePath()));
        }
        // path 由 operationKey（"<METHOD> <canonicalPath>"）派生，核心不额外暴露 path 访问器
        String path = entry.operationKey().substring(entry.method().length() + 1);
        if (PATH_TEMPLATE.matcher(path).find()) {
            reasons.add(new OpenApiParseContract.OperationBlockReason(
                    "OPENAPI_OPERATION_PATH_PARAM_MISSING", entry.nodePath()));
        }
        String operationId = entry.node().field("operationId") != null
                && entry.node().field("operationId").isString()
                ? entry.node().field("operationId").scalarText() : null;
        return new OpenApiParseContract.OpenApiOperationCandidate(
                entry.operationKey(), operationId, entry.method(), reasons.isEmpty(), reasons);
    }

    /** operation 级 security 覆盖（含显式空数组 = 无鉴权）；否则回落全局 security。 */
    private static OpenApiNode effectiveRequirements(OpenApiNode operation, OpenApiNode resolvedRoot) {
        OpenApiNode operationSecurity = operation.field("security");
        return operationSecurity != null ? operationSecurity : resolvedRoot.field("security");
    }
}
