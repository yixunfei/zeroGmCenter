package com.gmweb.openapiimport;

import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.security.TenantContext;
import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartFile;

/**
 * parse/preview 端点传输层（D06 §6.1/§7）：开放 POST /parse 与 POST /preview；类级权限与
 * DatasetAdminController 同强度（ADMIN + config:write），不在 SecurityConfig 加放行。
 * multipart/参数边界异常在本控制器局部映射为 400 VALIDATION_ERROR，不改变既有全局异常行为。
 */
@RestController
@RequestMapping("/api/data-platform/openapi")
@PreAuthorize("hasRole('ADMIN') and @authorizationService.has(authentication, 'config:write')")
public class OpenApiImportController {

    private final OpenApiParseService parseService;
    private final OpenApiImportService importService;

    public OpenApiImportController(OpenApiParseService parseService, OpenApiImportService importService) {
        this.parseService = parseService;
        this.importService = importService;
    }

    @PostMapping(value = "/parse", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public com.gmweb.web.ApiResponse<OpenApiParseContract.OpenApiParseResponse> parse(
            @RequestParam("document") MultipartFile document,
            @RequestParam(name = "dataSourceId", required = false) Long dataSourceId,
            Principal actor) throws java.io.IOException {
        return com.gmweb.web.ApiResponse.ok(parseService.parse(document, dataSourceId, actor.getName()));
    }

    /**
     * preview（D06 §6.1 切片 B）：重传文档 + 选择集；字段缺失/类型转换由 service 层以
     * 固定码拒绝（带审计），multipart 边界沿用 parse 的局部映射。
     */
    @PostMapping(value = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public com.gmweb.web.ApiResponse<OpenApiPreviewContract.OpenApiPreviewResponse> preview(
            @RequestParam("document") MultipartFile document,
            @RequestParam(name = "dataSourceId", required = false) Long dataSourceId,
            @RequestParam(name = "dataSourceConfigVersion", required = false) Long dataSourceConfigVersion,
            @RequestParam(name = "operationKey", required = false) String operationKey,
            @RequestParam(name = "operationId", required = false) String operationId,
            @RequestParam(name = "pathParamValues", required = false) String pathParamValues,
            @RequestParam(name = "selections", required = false) String selections,
            Principal actor) throws java.io.IOException {
        return com.gmweb.web.ApiResponse.ok(importService.preview(document, dataSourceId,
                dataSourceConfigVersion, operationKey, operationId, pathParamValues, selections,
                actor.getName()));
    }

    /**
     * submit（D06 §6.5 切片 C）：先租户、再授权（类级），未授权不读文档。
     * multipart：document + dataSourceId + dataSourceConfigVersion + operationKey +
     * 可选 operationId + datasetMode + dataset/binding JSON。复用既有 BindingForm/分页 record。
     */
    @PostMapping(value = "/submit", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public com.gmweb.web.ApiResponse<BindingView> submit(
            @RequestParam("document") MultipartFile document,
            @RequestParam("dataSourceId") Long dataSourceId,
            @RequestParam("dataSourceConfigVersion") Long dataSourceConfigVersion,
            @RequestParam("operationKey") String operationKey,
            @RequestParam(name = "operationId", required = false) String operationId,
            @RequestParam(name = "pathParamValues", required = false) String pathParamValues,
            @RequestParam("datasetMode") String datasetMode,
            @RequestParam(name = "datasetId", required = false) Long datasetId,
            @RequestParam(name = "bindingId", required = false) Long bindingId,
            @RequestParam(name = "bindingVersion", required = false) Long bindingVersion,
            @RequestParam(name = "dataset", required = false) String dataset,
            @RequestParam("binding") String binding,
            Principal actor) throws java.io.IOException {
        TenantContext.require();
        return com.gmweb.web.ApiResponse.ok(importService.submit(document, dataSourceId,
                dataSourceConfigVersion, operationKey, operationId, pathParamValues, datasetMode,
                datasetId, bindingId, bindingVersion, dataset, binding, actor.getName()));
    }

    /** 安全失败：HTTP 400 + VALIDATION_ERROR 信封，结构化承载 FAILED/errors（§3.1/§5/§6.1）。 */
    @ExceptionHandler(OpenApiImportRejection.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    com.gmweb.web.ApiResponse<Void> rejected(OpenApiImportRejection rejection) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("status", "FAILED");
        if (rejection.documentSha256() != null) {
            fields.put("documentSha256", rejection.documentSha256());
        }
        if (rejection.operation() != null) {
            // FAILED 分支 operation 只含 method+digest+idPresent（§6.1/§9.1 规则 8），parse 拒绝恒缺省
            fields.put("operation", rejection.operation());
        }
        fields.put("errors", rejection.errors());
        return com.gmweb.web.ApiResponse.failure("VALIDATION_ERROR", "OpenAPI document rejected", false, fields);
    }

    /** servlet multipart 边界由 OpenApiImportErrorAdvice 局部映射（handler 选择前不可达）。 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    com.gmweb.web.ApiResponse<Void> badParameter(MethodArgumentTypeMismatchException ex) {
        // 参数转换失败（可能先于方法授权）：无完整文档可读，摘要缺省，不读未授权文档补审计
        return rejectedEnvelope();
    }

    /** 本导入边界可响应拒绝的统一 400 信封：FAILED/errors 结构化载荷（§6.1）。 */
    static com.gmweb.web.ApiResponse<Void> rejectedEnvelope() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("status", "FAILED");
        fields.put("errors", List.of(OpenApiParseContract.OpenApiParseError.ofCode("VALIDATION_ERROR")));
        return com.gmweb.web.ApiResponse.failure("VALIDATION_ERROR", "Invalid request parameter", false, fields);
    }
}
