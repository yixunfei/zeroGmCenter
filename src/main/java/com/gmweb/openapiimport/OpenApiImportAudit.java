package com.gmweb.openapiimport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 导入审计适配（D06 §9/§9.1）：OPENAPI_IMPORT_PARSED（文档级，operation 三字段缺省）与
 * OPENAPI_IMPORT_REJECTED（拒绝/失败，REQUIRES_NEW 独立提交，回滚后仍存活）。detail 只含
 * 计数/哈希/ID/错误码/序数位置与固定码，零文档原文、零用户自由键、零凭据；标签有界
 * （result ∈ {PARSED, FAILED}，code 取自固定错误码表）。不修改全局 AuditService 语义。
 */
@Service
public class OpenApiImportAudit {

    static final String ACTION_PARSED = "OPENAPI_IMPORT_PARSED";
    static final String ACTION_REJECTED = "OPENAPI_IMPORT_REJECTED";
    static final String ACTION_SUBMITTED = "OPENAPI_IMPORT_SUBMITTED";
    static final String TARGET = "openapi-import";

    private final AuditService audits;
    private final ObjectMapper mapper;
    private final MeterRegistry registry;
    private final TransactionTemplate requiresNew;

    public OpenApiImportAudit(AuditService audits, ObjectMapper mapper, MeterRegistry registry,
                              PlatformTransactionManager transactions) {
        this.audits = audits;
        this.mapper = mapper;
        this.registry = registry;
        this.requiresNew = new TransactionTemplate(transactions);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** parse 成功：文档级事件（N24）——禁止任选候选 operation 或伪造 operationDigest。 */
    public void parsed(String operator, String documentSha256, int documentBytes,
                       OpenApiParseContract.OpenApiParseSummary summary) {
        TenantContext.require(); // 导入适配层前置条件：缺有效租户零写入（审计与指标均不落），不改全局回退
        Map<String, Object> detail = base(documentSha256, documentBytes);
        detail.put("status", "PARSED");
        detail.put("openapiVersion", summary.openapiVersion());
        detail.put("paths", summary.paths());
        detail.put("operations", summary.operations());
        detail.put("getOperations", summary.getOperations());
        detail.put("operationsWithOperationId", summary.operationsWithOperationId());
        detail.put("schemas", summary.schemas());
        detail.put("componentParameters", summary.componentParameters());
        detail.put("ignoredUnknownFields", summary.ignoredUnknownFields());
        detail.put("refCount", summary.refCount());
        detail.put("refBudgetUsed", summary.refBudgetUsed());
        if (summary.dataSource() != null) {
            detail.put("dataSourceId", summary.dataSource().dataSourceId());
            detail.put("dataSourceConfigVersion", summary.dataSource().configVersion());
            if (summary.dataSource().remoteConnectionId() != null) {
                detail.put("remoteConnectionId", summary.dataSource().remoteConnectionId());
            }
        }
        record(operator, ACTION_PARSED, detail);
        registry.counter("openapi_import_parse_total", "result", "PARSED").increment();
    }

    /**
     * parse 拒绝（解析/鉴权/资源）：FAILED + 安全错误码；REQUIRES_NEW 独立提交。
     * 早期失败一律不携带 operation 三字段（§9.1 分场景规则，N24）。
     */
    public void rejected(String operator, String documentSha256, Integer documentBytes,
                         List<OpenApiParseContract.OpenApiParseError> errors, String stage) {
        TenantContext.require(); // 成功/失败两入口统一要求有效租户；缺上下文零写入
        Map<String, Object> detail = base(documentSha256, documentBytes);
        detail.put("status", "FAILED");
        detail.put("stage", stage);
        detail.put("errors", codes(errors));
        requiresNew.executeWithoutResult(state -> record(operator, ACTION_REJECTED, detail));
        String code = errors.isEmpty() ? "VALIDATION_ERROR" : errors.get(0).code();
        registry.counter("openapi_import_parse_total", "result", "FAILED").increment();
        registry.counter("openapi_import_rejected_total", "code", code).increment();
    }

    /**
     * preview 拒绝（D06 §9.1 分场景规则）：三字段仅当请求携带声明 operationKey 时由声明 key
     * 确定性计算（与定位成败无关）；NOT_SELECTED/早期失败三字段缺省。REQUIRES_NEW 独立提交。
     */
    public void previewRejected(String operator, String documentSha256, Integer documentBytes,
                                List<OpenApiParseContract.OpenApiParseError> errors,
                                OpenApiPreviewContract.PreviewAuditContext context) {
        TenantContext.require(); // 成功/失败两入口统一要求有效租户；缺上下文零写入
        Map<String, Object> detail = base(documentSha256, documentBytes);
        detail.put("status", "FAILED");
        detail.put("stage", "preview");
        detail.put("errors", codes(errors));
        if (context != null) {
            if (context.operationMethod() != null) {
                detail.put("operationMethod", context.operationMethod());
            }
            if (context.operationDigest() != null) {
                detail.put("operationDigest", context.operationDigest());
            }
            if (context.operationIdPresent() != null) {
                detail.put("operationIdPresent", context.operationIdPresent());
            }
            if (context.dataSourceId() != null) {
                detail.put("dataSourceId", context.dataSourceId());
            }
            if (context.dataSourceConfigVersion() != null) {
                detail.put("dataSourceConfigVersion", context.dataSourceConfigVersion());
            }
        }
        requiresNew.executeWithoutResult(state -> record(operator, ACTION_REJECTED, detail));
        String code = errors.isEmpty() ? "VALIDATION_ERROR" : errors.get(0).code();
        registry.counter("openapi_import_parse_total", "result", "FAILED").increment();
        registry.counter("openapi_import_rejected_total", "code", code).increment();
    }

    /**
     * submit 拒绝（D06 §9）：stage ∈ {submit, game, metadata, mapping, transaction}。
     * 携带声明 key 时三字段由调用方按声明公式填入；未携带声明 key 时三字段缺省。
     * REQUIRES_NEW，回滚后仍存活，且不记录 operationKey/operationId/path 原文。
     */
    public void submitRejected(String operator, String documentSha256, Integer documentBytes,
                               List<OpenApiParseContract.OpenApiParseError> errors, String stage,
                               OpenApiPreviewContract.PreviewAuditContext context) {
        TenantContext.require();
        Map<String, Object> detail = operationDetail(documentSha256, documentBytes, context);
        detail.put("status", "FAILED");
        detail.put("stage", stage);
        detail.put("errors", codes(errors));
        requiresNew.executeWithoutResult(state -> record(operator, ACTION_REJECTED, detail));
        String code = errors.isEmpty() ? "VALIDATION_ERROR" : errors.get(0).code();
        registry.counter("openapi_import_rejected_total", "code", code).increment();
    }

    /**
     * 路径 B 成功审计：必须由调用方在 dataset+binding 的同一事务内调用，随该事务提交或回滚。
     * bindingAction=CREATE；不记录原文。
     */
    public void submittedInCurrentTransaction(String operator, String documentSha256,
                                              Integer documentBytes,
                                              OpenApiPreviewContract.PreviewAuditContext context,
                                              String bindingAction, Long bindingId, long datasetId) {
        TenantContext.require();
        Map<String, Object> detail = submittedDetail(documentSha256, documentBytes, context,
                bindingAction, bindingId, datasetId);
        record(operator, ACTION_SUBMITTED, detail);
    }

    /**
     * 路径 A 成功审计：saveBinding 已提交后独立写入。UPDATE 携带 bindingId，CREATE 不携带。
     */
    public void submittedAfterBinding(String operator, String documentSha256, Integer documentBytes,
                                      OpenApiPreviewContract.PreviewAuditContext context,
                                      String bindingAction, Long bindingId, long datasetId) {
        TenantContext.require();
        Map<String, Object> detail = submittedDetail(documentSha256, documentBytes, context,
                bindingAction, bindingId, datasetId);
        requiresNew.executeWithoutResult(state -> record(operator, ACTION_SUBMITTED, detail));
    }

    private Map<String, Object> submittedDetail(String documentSha256, Integer documentBytes,
                                                OpenApiPreviewContract.PreviewAuditContext context,
                                                String bindingAction, Long bindingId, long datasetId) {
        Map<String, Object> detail = operationDetail(documentSha256, documentBytes, context);
        detail.put("status", "REGISTERED_CAPABLE");
        detail.put("bindingAction", bindingAction);
        detail.put("datasetId", datasetId);
        if (bindingId != null) {
            detail.put("bindingId", bindingId);
        }
        return detail;
    }

    private Map<String, Object> operationDetail(String documentSha256, Integer documentBytes,
                                                OpenApiPreviewContract.PreviewAuditContext context) {
        Map<String, Object> detail = base(documentSha256, documentBytes);
        if (context != null) {
            if (context.operationMethod() != null) {
                detail.put("operationMethod", context.operationMethod());
            }
            if (context.operationDigest() != null) {
                detail.put("operationDigest", context.operationDigest());
            }
            if (context.operationIdPresent() != null) {
                detail.put("operationIdPresent", context.operationIdPresent());
            }
            if (context.dataSourceId() != null) {
                detail.put("dataSourceId", context.dataSourceId());
            }
            if (context.dataSourceConfigVersion() != null) {
                detail.put("dataSourceConfigVersion", context.dataSourceConfigVersion());
            }
        }
        return detail;
    }

    private Map<String, Object> base(String documentSha256, Integer documentBytes) {
        Map<String, Object> detail = new LinkedHashMap<>();
        if (documentSha256 != null) {
            detail.put("documentSha256", documentSha256);
        }
        if (documentBytes != null) {
            detail.put("documentBytes", documentBytes);
        }
        return detail;
    }

    private List<String> codes(List<OpenApiParseContract.OpenApiParseError> errors) {
        List<String> codes = new ArrayList<>();
        for (OpenApiParseContract.OpenApiParseError error : errors) {
            codes.add(error.code());
        }
        return codes;
    }

    private void record(String operator, String action, Map<String, Object> detail) {
        String json;
        try {
            json = mapper.writeValueAsString(detail);
        } catch (Exception e) {
            json = action; // detail 全部为计数/哈希/固定码，序列化失败只回退到固定串，无用户数据
        }
        audits.record(operator, action, TARGET, json);
    }
}
