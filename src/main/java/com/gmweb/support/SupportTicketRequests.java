package com.gmweb.support;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Set;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

/** Bounded, local JSON boundary; IDs never pass through floating point or scalar coercion. */
@Component
public class SupportTicketRequests {
  private final ObjectReader reader;

  public SupportTicketRequests(ObjectMapper json) {
    reader = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  }

  public record Create(String playerId, String orderTransactionId, String commandTaskId, String title, String description) {
    public Create {
      id(playerId);
      if (commandTaskId != null) id(commandTaskId);
      if (orderTransactionId != null) {
        text(orderTransactionId, 255, true);
      }
      title = text(title, 120, true);
      description = text(description, 4000, false);
    }
  }
  public record Change(String expectedVersion, String body, String status) {
    public Change {
      version(expectedVersion);
      body = text(body, 2000, true);
      if (status != null) state(status);
    }
  }
  public record Review(String expectedVersion, String definitionKey, String definitionVersion, String reason) {
    public Review {
      version(expectedVersion);
      if (definitionKey == null || !definitionKey.matches("[a-z0-9][a-z0-9.-]{0,99}")) throw invalid();
      if (id(definitionVersion) > Integer.MAX_VALUE) throw invalid();
      reason = text(reason, 2000, true);
    }
  }
  public record Evidence(String expectedVersion, String caption) {
    public Evidence { version(expectedVersion); caption = text(caption, 500, true); }
  }
  public record EvidenceUpload(Evidence form, MultipartFile file) {}

  public EvidenceUpload evidence(HttpServletRequest request) {
    if (!(request instanceof MultipartHttpServletRequest multipart)
        || !request.getParameterMap().keySet().equals(Set.of("expectedVersion", "caption"))
        || !multipart.getMultiFileMap().keySet().equals(Set.of("file"))) throw invalid();
    for (String field : List.of("expectedVersion", "caption"))
      if (request.getParameterValues(field) == null || request.getParameterValues(field).length != 1) throw invalid();
    var files = multipart.getFiles("file");
    if (files.size() != 1) throw invalid();
    return new EvidenceUpload(new Evidence(request.getParameter("expectedVersion"), request.getParameter("caption")), files.get(0));
  }

  public Review review(HttpServletRequest request) {
    JsonNode root = read(request, Set.of("expectedVersion", "definitionKey", "definitionVersion", "reason"));
    return new Review(string(root, "expectedVersion", true), string(root, "definitionKey", true),
        string(root, "definitionVersion", true), string(root, "reason", true));
  }

  public Create create(HttpServletRequest request) {
    JsonNode root = read(request, Set.of("playerId", "orderTransactionId", "commandTaskId", "title", "description"));
    String player = string(root, "playerId", true);
    id(player);
    String command = string(root, "commandTaskId", false);
    if (command != null) id(command);
    String order = string(root, "orderTransactionId", false);
    if (order != null && (order.isBlank() || order.length() > 255)) throw invalid();
    return new Create(player, order, command, text(string(root, "title", true), 120, true),
        text(string(root, "description", true), 4000, false));
  }

  public Change change(HttpServletRequest request, boolean statusChange) {
    JsonNode root = read(request, statusChange ? Set.of("expectedVersion", "body", "status") : Set.of("expectedVersion", "body"));
    String version = string(root, "expectedVersion", true);
    version(version);
    String status = statusChange ? state(string(root, "status", true)) : null;
    return new Change(version, text(string(root, "body", true), 2000, true), status);
  }

  private JsonNode read(HttpServletRequest request, Set<String> fields) {
    try {
      byte[] input = request.getInputStream().readNBytes(32_769);
      if (input.length > 32_768) throw invalid();
      JsonNode root = reader.readValue(input);
      if (root == null || !root.isObject()) throw invalid();
      var names = root.fieldNames();
      while (names.hasNext()) if (!fields.contains(names.next())) throw invalid();
      return root;
    } catch (IOException failure) {
      throw invalid();
    }
  }

  private static String string(JsonNode root, String name, boolean required) {
    JsonNode value = root.get(name);
    if (!required && (value == null || value.isNull())) return null;
    if (value == null || !value.isTextual()) throw invalid();
    return value.textValue();
  }

  static String text(String value, int limit, boolean required) {
    if (value == null || value.length() > limit || (required && value.isBlank()) || value.indexOf('\0') >= 0) throw invalid();
    for (int i = 0; i < value.length(); i++) {
      char unit = value.charAt(i);
      if (Character.isHighSurrogate(unit)) {
        if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) throw invalid();
      } else if (Character.isLowSurrogate(unit)) throw invalid();
    }
    return value.strip();
  }

  public static long id(String value) {
    long result = version(value);
    if (result == 0) throw invalid();
    return result;
  }

  public static long version(String value) {
    if (value == null || !value.matches("0|[1-9][0-9]{0,18}")) throw invalid();
    try { return Long.parseLong(value); } catch (NumberFormatException failure) { throw invalid(); }
  }

  public static String state(String value) {
    if (!Set.of("OPEN", "IN_PROGRESS", "RESOLVED").contains(value)) throw invalid();
    return value;
  }

  public static String key(String value) {
    if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{15,99}")) throw invalid();
    return value;
  }

  private static IllegalArgumentException invalid() { return new IllegalArgumentException("工单请求参数无效"); }
}
