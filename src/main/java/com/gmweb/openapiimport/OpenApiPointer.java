package com.gmweb.openapiimport;

import java.util.ArrayList;
import java.util.List;

/**
 * RFC 6901 JSON Pointer 的受限形式：必须以 # 开头；只解析同文档指针。
 * 非法转义（~ 未成对 / ~0 ~1 之外的组合）单独拒绝；远程/跨文件/file: 在分类阶段拒绝。
 */
record OpenApiPointer(String rawRef, String canonical, List<String> segments) {

    enum Reject { REMOTE, EXTERNAL, FILE_SCHEME, BAD_ESCAPE }

    record Parsed(OpenApiPointer pointer, Reject reject) {
    }

    /**
     * 解析 ref 字符串；BAD_ESCAPE 直接抛出；其余返回 pointer 或拒绝分类。
     */
    static Parsed parse(String ref) {
        if (ref.isEmpty()) {
            return new Parsed(null, Reject.EXTERNAL);
        }
        String scheme = OpenApiSyntax.schemeOf(ref);
        if (scheme != null) {
            // file: 一律 FILE_SCHEME（独立码便于审计区分）；其余带 "://" 的 scheme 是远程 URL
            if (scheme.equals("file")) {
                return new Parsed(null, Reject.FILE_SCHEME);
            }
            boolean schemeAuthority = ref.length() > scheme.length() + 2
                    && ref.charAt(scheme.length() + 1) == '/' && ref.charAt(scheme.length() + 2) == '/';
            return new Parsed(null, schemeAuthority ? Reject.REMOTE : Reject.FILE_SCHEME);
        }
        if (ref.charAt(0) != '#') {
            return new Parsed(null, Reject.EXTERNAL);
        }
        if (ref.length() == 1) {
            return new Parsed(new OpenApiPointer(ref, "#", new ArrayList<>()), null);
        }
        if (ref.charAt(1) != '/') {
            throw badEscape(ref);
        }
        String[] rawSegments = ref.substring(2).split("/", -1);
        List<String> segments = new ArrayList<>(rawSegments.length);
        for (String raw : rawSegments) {
            segments.add(unescape(raw, ref));
        }
        return new Parsed(new OpenApiPointer(ref, canonicalOf(segments), segments), null);
    }

    private static String unescape(String segment, String ref) {
        StringBuilder sb = new StringBuilder(segment.length());
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c != '~') {
                sb.append(c);
                continue;
            }
            if (i + 1 >= segment.length()) {
                throw badEscape(ref);
            }
            char next = segment.charAt(++i);
            if (next == '1') {
                sb.append('/');
            } else if (next == '0') {
                sb.append('~');
            } else {
                throw badEscape(ref);
            }
        }
        return sb.toString();
    }

    /** 规范形式：段反转义后再统一转义，用于缓存与循环栈比较（同目标的书写变体归一）。 */
    static String canonicalOf(List<String> segments) {
        StringBuilder sb = new StringBuilder("#");
        for (String segment : segments) {
            sb.append('/');
            for (int i = 0; i < segment.length(); i++) {
                char c = segment.charAt(i);
                if (c == '/') {
                    sb.append("~1");
                } else if (c == '~') {
                    sb.append("~0");
                } else {
                    sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    /** 被拒目标前缀的固定枚举（§9.1 规则 3），用于白名单拒绝的 refTargetClass。 */
    static String targetClassOf(List<String> segments) {
        if (segments.size() >= 2 && segments.get(0).equals("components")) {
            return switch (segments.get(1)) {
                case "examples" -> "components.examples";
                case "headers" -> "components.headers";
                case "links" -> "components.links";
                case "callbacks" -> "components.callbacks";
                case "pathItems" -> "components.pathItems";
                default -> "other";
            };
        }
        return "other";
    }

    private static OpenApiParseException badEscape(String ref) {
        return new OpenApiParseException(OpenApiDiagnostic.ref(
                OpenApiErrorCode.OPENAPI_REF_BAD_ESCAPE, null, null, null,
                OpenApiDigests.sha256Hex(ref), "other"));
    }
}
