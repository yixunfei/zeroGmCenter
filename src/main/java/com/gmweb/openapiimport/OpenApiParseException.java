package com.gmweb.openapiimport;

/**
 * 解析核心失败异常：携带一个安全诊断。message 只由诊断的脱敏表示构成，
 * 底层 parser 异常原文与文档片段从不透传。
 */
public class OpenApiParseException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final OpenApiDiagnostic diagnostic;

    public OpenApiParseException(OpenApiDiagnostic diagnostic) {
        super(diagnostic.toString());
        this.diagnostic = diagnostic;
    }

    public OpenApiDiagnostic diagnostic() {
        return diagnostic;
    }
}
