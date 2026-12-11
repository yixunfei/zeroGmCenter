package com.gmweb.openapiimport;

import java.io.IOException;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * parse 端点编排（D06 §13 切片 A2）：有界读取（max+1）→ 内存解析 → 鉴权子集 → GET 候选 →
 * 只读连接建议 → 审计/指标 → 显式 DTO。每请求重新解析，不缓存原文、不持久化、不产生
 * "已登记"状态。拒绝路径先落审计再抛 {@link OpenApiImportRejection}，响应/日志/审计零原文。
 */
@Service
public class OpenApiParseService {

    private final OpenApiParseLimits limits;
    private final OpenApiImportAudit audit;
    private final OpenApiConnectionAdvisor advisor;
    private final OpenApiAuthMapper auth = new OpenApiAuthMapper();

    public OpenApiParseService(OpenApiParseLimits limits, OpenApiImportAudit audit,
                               OpenApiConnectionAdvisor advisor) {
        this.limits = limits;
        this.audit = audit;
        this.advisor = advisor;
    }

    public OpenApiParseContract.OpenApiParseResponse parse(MultipartFile document, Long dataSourceId,
                                                          String operator) throws IOException {
        OpenApiDocumentSource.RawInput input;
        try {
            input = OpenApiDocumentSource.fromStream(document.getInputStream(), limits);
        } catch (OpenApiParseException e) {
            // 超限/编码失败发生在完整读取前：允许缺省 documentSha256（§3.1 传输纪律）
            throw reject(operator, null, null, List.of(parseError(e.diagnostic(), limits)));
        }
        OpenApiParseResult result;
        try {
            result = new OpenApiDocumentParser(limits).parse(input.rawBytes());
        } catch (OpenApiParseException e) {
            throw reject(operator, input.documentSha256(), input.size(),
                    List.of(parseError(e.diagnostic(), limits)));
        }
        return success(operator, input, result, dataSourceId);
    }

    /** TOO_LARGE 诊断在端点面补齐 {limit, receivedFirst: max+1}（§3.1），其余原样投影。 */
    static OpenApiParseContract.OpenApiParseError parseError(OpenApiDiagnostic diagnostic,
                                                             OpenApiParseLimits limits) {
        OpenApiParseContract.OpenApiParseError error = OpenApiParseContract.OpenApiParseError.from(diagnostic);
        if (diagnostic.code() == OpenApiErrorCode.OPENAPI_INPUT_TOO_LARGE && diagnostic.limit() == null) {
            return new OpenApiParseContract.OpenApiParseError(error.code(), error.line(), error.nodePath(),
                    error.keyDigest(), error.refSanitized(), error.refDigest(), error.refTargetClass(),
                    limits.maxBytes(), limits.maxBytes() + 1);
        }
        return error;
    }

    private OpenApiParseContract.OpenApiParseResponse success(String operator,
                                                             OpenApiDocumentSource.RawInput input,
                                                             OpenApiParseResult result,
                                                             Long dataSourceId) {
        OpenApiNode root = result.resolvedRoot();
        var schemes = auth.extractSchemes(root);
        var globalFailure = auth.evaluate(root.field("security"), schemes, "document");
        if (globalFailure != null) {
            // 全局 security 引用被拒 scheme → 整文档 FAILED（§3.4，N7）
            throw reject(operator, input.documentSha256(), input.size(), List.of(failureOf(globalFailure)));
        }
        var candidates = OpenApiOperationCandidates.build(result.index(), root, schemes, auth);
        OpenApiParseContract.OpenApiParseSummary summary = summary(operator, input, result, root, dataSourceId);
        audit.parsed(operator, input.documentSha256(), input.size(), summary);
        return new OpenApiParseContract.OpenApiParseResponse("PARSED", input.documentSha256(),
                input.size(), summary, candidates, null);
    }

    private OpenApiParseContract.OpenApiParseSummary summary(String operator,
                                                            OpenApiDocumentSource.RawInput input,
                                                            OpenApiParseResult result, OpenApiNode root,
                                                            Long dataSourceId) {
        java.util.Set<String> serverEndpoints = OpenApiConnectionAdvisor.serverEndpoints(root);
        OpenApiParseContract.DataSourceSnapshot snapshot = null;
        if (dataSourceId != null) {
            try {
                snapshot = advisor.requireSnapshot(dataSourceId);
            } catch (IllegalArgumentException | IllegalStateException e) {
                // 资源拒绝（不存在/跨租户/禁用/类型错配/配置损坏）：固定码诊断，不回显
                // 请求参数或连接名称；安全 400 + 恰一 REJECTED、无 PARSED（V01 FAILURE-01）
                throw reject(operator, input.documentSha256(), input.size(),
                        List.of(OpenApiParseContract.OpenApiParseError.ofCode("VALIDATION_ERROR")));
            }
        }
        return new OpenApiParseContract.OpenApiParseSummary(
                result.openapiVersion(), result.paths(), result.index().operations(),
                result.index().getOperations(), result.index().operationsWithOperationId(),
                result.schemas(), result.componentParameters(), result.ignoredUnknownFields(),
                result.refCount(), result.refBudgetUsed(),
                List.copyOf(serverEndpoints), schemeProjections(root), snapshot,
                advisor.suggestions(serverEndpoints));
    }

    private List<OpenApiParseContract.SecuritySchemeProjection> schemeProjections(OpenApiNode root) {
        var schemes = auth.extractSchemes(root);
        List<OpenApiParseContract.SecuritySchemeProjection> projections = new java.util.ArrayList<>();
        for (OpenApiAuthMapper.SchemeProjection scheme : schemes.values()) {
            projections.add(new OpenApiParseContract.SecuritySchemeProjection(
                    scheme.schemeKey(), scheme.type(), scheme.name(), scheme.in(),
                    scheme.scheme(), scheme.supported()));
        }
        return projections;
    }

    private static OpenApiParseContract.OpenApiParseError failureOf(OpenApiAuthMapper.RequirementFailure failure) {
        return new OpenApiParseContract.OpenApiParseError(failure.code(), null, failure.nodePath(),
                failure.keyDigest(), null, null, null, null, null);
    }

    private OpenApiImportRejection reject(String operator, String documentSha256, Integer documentBytes,
                                          List<OpenApiParseContract.OpenApiParseError> errors) {
        audit.rejected(operator, documentSha256, documentBytes, errors, "parse");
        return new OpenApiImportRejection(documentSha256, documentBytes, errors);
    }
}
