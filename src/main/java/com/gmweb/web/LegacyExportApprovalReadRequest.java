package com.gmweb.web;

import com.gmweb.service.LegacyExportApprovalReadService.QueryParameter;
import com.gmweb.service.LegacyExportApprovalReadService.Request;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Captures observations without deciding whether an input is valid. */
final class LegacyExportApprovalReadRequest {
  private LegacyExportApprovalReadRequest() {}
  static Request observe(HttpServletRequest request) throws IOException {
    List<QueryParameter> query = new ArrayList<>();
    String raw = request.getQueryString();
    if (raw != null && !raw.isEmpty()) {
      for (String pair : raw.split("&", -1)) {
        int equals = pair.indexOf('=');
        String name = equals < 0 ? pair : pair.substring(0, equals);
        String value = equals < 0 ? "" : pair.substring(equals + 1);
        query.add(new QueryParameter(decode(name), decode(value)));
      }
    }
    return new Request(query, headers(request, "X-Game"), headers(request, "X-Environment"),
        headers(request, "X-Zone"), request.getInputStream().read() != -1);
  }
  private static List<String> headers(HttpServletRequest request, String name) {
    return Collections.list(request.getHeaders(name));
  }
  private static String decode(String value) { return URLDecoder.decode(value, StandardCharsets.UTF_8); }
}
