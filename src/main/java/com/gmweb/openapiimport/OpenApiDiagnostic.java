package com.gmweb.openapiimport;

import java.util.Objects;

/**
 * 安全诊断载荷（D06 §9.1 规则 1–4）：错误只含稳定 code、可得 line、序数 nodePath 与摘要。
 * 任何字段都不携带用户自由键、指针原文、文档片段或凭据；refSanitized 仅允许 scheme://host:port。
 * 该记录可经 Jackson 序列化并独立验证（见 OpenApiParserDiagnosticsTest）。
 */
public record OpenApiDiagnostic(
        OpenApiErrorCode code,
        Integer line,
        String nodePath,
        String keyDigest,
        String refSanitized,
        String refDigest,
        String refTargetClass,
        Integer limit,
        Integer foundFirst) {

    public OpenApiDiagnostic {
        Objects.requireNonNull(code, "code");
    }

    public static OpenApiDiagnostic of(OpenApiErrorCode code, Integer line, String nodePath) {
        return new OpenApiDiagnostic(code, line, nodePath, null, null, null, null, null, null);
    }

    public static OpenApiDiagnostic key(OpenApiErrorCode code, Integer line, String nodePath, String keyDigest) {
        return new OpenApiDiagnostic(code, line, nodePath, keyDigest, null, null, null, null, null);
    }

    public static OpenApiDiagnostic ref(OpenApiErrorCode code, Integer line, String nodePath,
                                        String refSanitized, String refDigest, String refTargetClass) {
        return new OpenApiDiagnostic(code, line, nodePath, null, refSanitized, refDigest, refTargetClass, null, null);
    }

    public static OpenApiDiagnostic limit(OpenApiErrorCode code, String nodePath, int limit, int foundFirst) {
        return new OpenApiDiagnostic(code, null, nodePath, null, null, null, null, limit, foundFirst);
    }

    /** 稳定字符串表示，仅含 code 与脱敏位置字段，可安全进入异常消息。 */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(code.name());
        if (line != null) {
            sb.append(" (line ").append(line).append(')');
        }
        if (nodePath != null) {
            sb.append(" at ").append(nodePath);
        }
        if (refTargetClass != null) {
            sb.append(" refTargetClass=").append(refTargetClass);
        }
        return sb.toString();
    }
}
