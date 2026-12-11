package com.gmweb.openapiimport;

import java.util.List;

/**
 * preview 端点公开契约（D06 §6.1/§6.2/§5）：非 FAILED 响应只承载人工选择回显面
 * （operation 三字段表示、映射候选、分页建议与缺口清单）；FAILED 响应走
 * OpenApiImportRejection → 400 VALIDATION_ERROR 信封，分支只含
 * status/documentSha256/operation?/errors[]，不含 mappingCandidates/paginationHints/missing。
 * 响应永不回显 operationKey/operationId/canonical path 原文（§9.1 规则 8）。
 */
public final class OpenApiPreviewContract {

    private OpenApiPreviewContract() {
    }

    /** operation 的唯一可审计/可展示表示：method + SHA-256(operationKey) 摘要 + 请求携带 id 事实。 */
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OpenApiOperationRef(String operationMethod, String operationDigest,
                                      Boolean operationIdPresent) {

        /** 安全表示：不含 operationKey/operationId/canonical path 原文。 */
        @Override
        public String toString() {
            return "OpenApiOperationRef{operationMethod=" + operationMethod
                    + ", operationIdPresent=" + operationIdPresent + "}";
        }
    }

    /** 非 FAILED preview 响应：status ∈ {MAPPING_PENDING, REGISTERED_CAPABLE}。 */
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OpenApiPreviewResponse(
            String status,
            String documentSha256,
            OpenApiOperationRef operation,
            List<OpenApiMappingCandidate> mappingCandidates,
            OpenApiPaginationHints paginationHints,
            List<OpenApiPreviewMissing> missing) {

        /** 安全表示：只含计数与状态，不含候选名称原文。 */
        @Override
        public String toString() {
            return "OpenApiPreviewResponse{status=" + status
                    + ", mappingCandidates=" + (mappingCandidates == null ? 0 : mappingCandidates.size())
                    + ", missing=" + (missing == null ? 0 : missing.size()) + "}";
        }
    }

    /**
     * 映射候选：physical 为服务端重算的指针点路径（§3.5），logical 默认等于 physical；
     * enum ≤20 全量展示、>20 仅计数（enumValues 为 null）。只供人工确认，不自动持久化。
     */
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OpenApiMappingCandidate(
            String physical, String logical, String valueType, boolean nullable,
            List<String> enumValues, Integer enumValueCount) {
    }

    /** 分页建议（§3.6）：仅高亮，不自动落值；kind 取固定枚举字符串。 */
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OpenApiPaginationHints(List<ParamHint> paramCandidates,
                                         List<FieldHint> responseFieldCandidates) {
    }

    /** operation.parameters 命中启发式的参数候选（name/in 为操作者自身文档展示面）。 */
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record ParamHint(String name, String in, String kind) {
    }

    /** 200 响应 schema 属性候选：dotPath 为点路径，kind ∈ items/hasNext/cursor/pageEcho/offsetEcho。 */
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record FieldHint(String dotPath, String kind) {
    }

    /** 缺口清单：kind ∈ MAPPING/PAGINATION_SLOT/PAGINATION_FORM/BUDGET；detail 只含计数与固定句。 */
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OpenApiPreviewMissing(String kind, String detail) {
    }

    /** multipart selections 载荷的人工确认集合（服务端从 JSON part 解析，前端解析结果不采信）。 */
    public record PreviewSelections(List<MappingSelection> mappings, String paginationSlot) {
    }

    /** 单条人工确认映射：physical 必须在候选值域内；logical 允许重命名。 */
    public record MappingSelection(String physical, String logical) {
    }

    /** preview 拒绝事件的审计上下文（§9.1 分场景规则）：三字段仅在有声明 key 时非空。 */
    public record PreviewAuditContext(String operationMethod, String operationDigest,
                                      Boolean operationIdPresent, Long dataSourceId,
                                      Long dataSourceConfigVersion) {
    }
}
