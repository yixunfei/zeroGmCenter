package com.gmweb.datasource.http;

/**
 * 单一职责的 HTTP 资源路径校验：HTTP 数据源与 OpenAPI preview 模板替换共用同一规则，
 * 避免任一调用方复制较弱字符列表造成规则漂移。纯静态纯内存，零 IO 零网络。
 * 规则：以 / 开头且不以 // 开头、不含 ..、反斜杠、%、?、# 与任何空白字符。
 */
public final class HttpResourcePaths {

  private HttpResourcePaths() {}

  /** 校验并原样返回合法资源路径；非法抛出 IllegalArgumentException（消息不含调用方输入）。 */
  public static String requireValidPath(String path) {
    if (path == null || !path.startsWith("/") || path.startsWith("//") || path.contains("..")
        || path.contains("\\") || path.contains("%") || path.contains("?") || path.contains("#")
        || hasWhitespace(path))
      throw new IllegalArgumentException("请输入以 / 开头的资源路径，不包含地址、查询参数或相对路径");
    return path;
  }

  /**
   * 逐字符空白检测（H03-OPENAPI-PREVIEW-PATH-01）：不依赖正则 matches 的全文覆盖与
   * 默认点号不跨行语义——多个 LF、CRLF 等行终止符同样逐一命中，任何空白即拒绝。
   */
  private static boolean hasWhitespace(String path) {
    for (int i = 0; i < path.length(); i++) {
      if (Character.isWhitespace(path.charAt(i))) {
        return true;
      }
    }
    return false;
  }
}
