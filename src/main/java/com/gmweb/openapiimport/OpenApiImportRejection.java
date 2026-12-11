package com.gmweb.openapiimport;

import java.util.List;

/**
 * parse 端点安全拒绝：携带 FAILED 诊断分支载荷（D06 §5/§6.1）。message 只含固定码，
 * 不携带文档内容、operationKey、指针或凭据原文。
 */
public final class OpenApiImportRejection extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String documentSha256;
    private final Integer documentBytes;
    private final List<OpenApiParseContract.OpenApiParseError> errors;
    private final OpenApiPreviewContract.OpenApiOperationRef operation;

    public OpenApiImportRejection(String documentSha256, Integer documentBytes,
                                  List<OpenApiParseContract.OpenApiParseError> errors) {
        this(documentSha256, documentBytes, errors, null);
    }

    /** preview 拒绝：operation 三字段表示仅当定位/声明可用时非空（D06 §6.1 FAILED 分支）。 */
    public OpenApiImportRejection(String documentSha256, Integer documentBytes,
                                  List<OpenApiParseContract.OpenApiParseError> errors,
                                  OpenApiPreviewContract.OpenApiOperationRef operation) {
        super("OPENAPI_IMPORT_REJECTED " + (errors.isEmpty() ? "VALIDATION_ERROR" : errors.get(0).code()));
        this.documentSha256 = documentSha256;
        this.documentBytes = documentBytes;
        this.errors = List.copyOf(errors);
        this.operation = operation;
    }

    public OpenApiPreviewContract.OpenApiOperationRef operation() {
        return operation;
    }

    public String documentSha256() {
        return documentSha256;
    }

    public Integer documentBytes() {
        return documentBytes;
    }

    public List<OpenApiParseContract.OpenApiParseError> errors() {
        return errors;
    }
}
