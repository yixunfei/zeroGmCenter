package com.gmweb.openapiimport;

import java.util.regex.Pattern;

/**
 * server URL / RemoteConnection baseUrl 的安全展示（§9.1 规则 5）：只保留 scheme://host:port，
 * 去除 userinfo、path、query、fragment；清洗后非纯 scheme://host:port 形态整体丢弃。
 * 本类只做字符串投影，永不解析 DNS、永不访问其中的地址。
 */
public final class OpenApiEndpointSanitizer {

    private static final Pattern HOST_PORT = Pattern.compile("^[A-Za-z0-9.\\-]+(:[0-9]{1,5})?$");

    private OpenApiEndpointSanitizer() {
    }

    /** scheme://host:port 或 null（不可安全清洗的输入整体丢弃，不输出部分原文）。 */
    public static String endpoint(String url) {
        if (url == null) {
            return null;
        }
        int schemeEnd = url.indexOf("://");
        if (schemeEnd <= 0) {
            return null;
        }
        String scheme = url.substring(0, schemeEnd);
        if (!scheme.chars().allMatch(c -> Character.isLetterOrDigit(c) || c == '+' || c == '-' || c == '.')) {
            return null;
        }
        String rest = url.substring(schemeEnd + 3);
        // 先按 URL 语法隔离 authority（userinfo 只存在于 authority 内，不含 /?#），
        // 再在 authority 内去除 userinfo；禁止跨 authority 对整个剩余串取最后 @，
        // 否则 path/query/fragment 尾部会被误当主机（V01 SERVER-01 反例）。
        int cut = rest.length();
        int slash = rest.indexOf('/');
        if (slash >= 0) {
            cut = Math.min(cut, slash);
        }
        int query = rest.indexOf('?');
        if (query >= 0) {
            cut = Math.min(cut, query);
        }
        int fragment = rest.indexOf('#');
        if (fragment >= 0) {
            cut = Math.min(cut, fragment);
        }
        String authority = rest.substring(0, cut);
        int at = authority.lastIndexOf('@');
        String hostPort = at >= 0 ? authority.substring(at + 1) : authority;
        if (!HOST_PORT.matcher(hostPort).matches()) {
            return null;
        }
        return scheme.toLowerCase(java.util.Locale.ROOT) + "://" + hostPort;
    }
}
