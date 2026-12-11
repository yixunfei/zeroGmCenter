package com.gmweb.openapiimport;

import java.util.List;

/**
 * parse 端点公开响应契约（D06 §6.1/§5）：显式构造的 DTO，成功展示面与失败诊断面分支。
 * FAILED 响应只含 status/documentSha256?/errors；PARSED 响应不含 errors。
 * 不序列化 resolvedRoot、内部 index、原始文档或任何内部树。
 */
public final class OpenApiParseContract {

    private OpenApiParseContract() {
    }

    /** parse 响应：status ∈ {PARSED, FAILED}（§5 四态枚举的前两个成员）。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OpenApiParseResponse(
            String status,
            String documentSha256,
            Integer documentBytes,
            OpenApiParseSummary summary,
            List<OpenApiOperationCandidate> operations,
            List<OpenApiParseError> errors) {
    }

    /** 文档级摘要：只含计数、脱敏 server 与 securityScheme 结构白名单投影。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OpenApiParseSummary(
            String openapiVersion,
            int paths,
            int operations,
            int getOperations,
            int operationsWithOperationId,
            int schemas,
            int componentParameters,
            int ignoredUnknownFields,
            int refCount,
            int refBudgetUsed,
            List<String> servers,
            List<SecuritySchemeProjection> securitySchemes,
            DataSourceSnapshot dataSource,
            List<DataSourceSuggestion> suggestedDataSources) {

        /** 安全表示：只含计数，不含任何文档文本（§9.1）。 */
        @Override
        public String toString() {
            return "OpenApiParseSummary{openapiVersion=" + openapiVersion + ", paths=" + paths
                    + ", operations=" + operations + ", getOperations=" + getOperations
                    + ", operationsWithOperationId=" + operationsWithOperationId + ", schemas=" + schemas
                    + ", componentParameters=" + componentParameters + ", ignoredUnknownFields=" + ignoredUnknownFields
                    + ", refCount=" + refCount + ", refBudgetUsed=" + refBudgetUsed
                    + ", servers=" + (servers == null ? 0 : servers.size())
                    + ", securitySchemes=" + (securitySchemes == null ? 0 : securitySchemes.size())
                    + ", suggestedDataSources=" + (suggestedDataSources == null ? 0 : suggestedDataSources.size()) + "}";
        }
    }

    /** securityScheme 结构白名单投影（§3.4）：type/name/in/scheme + 固定 supported 布尔。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record SecuritySchemeProjection(
            String schemeKey, String type, String name, String in, String scheme, boolean supported) {

        /** 安全表示：不含 description/example/x- 子树值。 */
        @Override
        public String toString() {
            return "SecuritySchemeProjection{type=" + type + ", in=" + in + ", scheme=" + scheme
                    + ", supported=" + supported + "}";
        }
    }

    /** 连接快照：只取服务端真实关系（dataSourceId 为租户内 DataSource 主键，§6.0 ID 纪律）。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record DataSourceSnapshot(long dataSourceId, long configVersion, Long remoteConnectionId) {
    }

    /** 建议数据源：仅建议，不构成创建或改写 RemoteConnection 的授权（§3.3）。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record DataSourceSuggestion(long dataSourceId, long configVersion, Long remoteConnectionId) {
    }

    /** GET 候选（人工选择回显面，§6.2）：operationKey/operationId 仅存在于本展示面。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OpenApiOperationCandidate(
            String operationKey,
            String operationId,
            String method,
            boolean selectable,
            List<OperationBlockReason> blockReasons) {

        /** 安全表示：人工选择回显面之外（日志等）不含 operation 原文（§9.1 规则 8）。 */
        @Override
        public String toString() {
            return "OpenApiOperationCandidate{method=" + method + ", selectable=" + selectable
                    + ", blockReasons=" + blockReasons + "}";
        }
    }

    /** 候选不可选原因：固定码 + 序数 nodePath，无原文。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OperationBlockReason(String code, String nodePath) {
    }

    /** 失败诊断（§9.1 脱敏载荷）：与 OpenApiDiagnostic 同构，code 为稳定字符串。 */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record OpenApiParseError(
            String code,
            Integer line,
            String nodePath,
            String keyDigest,
            String refSanitized,
            String refDigest,
            String refTargetClass,
            Integer limit,
            Integer foundFirst) {

        public static OpenApiParseError from(OpenApiDiagnostic diagnostic) {
            return new OpenApiParseError(diagnostic.code().name(), diagnostic.line(), diagnostic.nodePath(),
                    diagnostic.keyDigest(), diagnostic.refSanitized(), diagnostic.refDigest(),
                    diagnostic.refTargetClass(), diagnostic.limit(), diagnostic.foundFirst());
        }

        /** 固定码型资源拒绝（无结构位置）。 */
        public static OpenApiParseError ofCode(String code) {
            return new OpenApiParseError(code, null, null, null, null, null, null, null, null);
        }

        /** 固定码 + 序数 nodePath + keyDigest 诊断（映射/鉴权类拒绝，无原文）。 */
        public static OpenApiParseError of(String code, String nodePath, String keyDigest) {
            return new OpenApiParseError(code, null, nodePath, keyDigest, null, null, null, null, null);
        }
    }
}
