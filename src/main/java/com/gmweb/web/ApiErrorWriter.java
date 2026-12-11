package com.gmweb.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ApiErrorWriter {
  private static final ObjectMapper JSON = new ObjectMapper();
  private ApiErrorWriter() {}
  public static void write(HttpServletResponse response, int status, String code, String message) throws IOException {
    response.setStatus(status);
    response.setContentType("application/json");
    response.setCharacterEncoding("UTF-8");
    var body = new LinkedHashMap<String, Object>();
    body.put("success", false); body.put("data", null); body.put("message", message);
    body.put("error", Map.of("code", code, "details", message, "retryable", false));
    response.getWriter().write(JSON.writeValueAsString(body));
  }
}
