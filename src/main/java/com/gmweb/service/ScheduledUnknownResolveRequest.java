package com.gmweb.service;

import static com.gmweb.service.ScheduledUnknownResolveException.Reason.*;
import static com.gmweb.service.ScheduledUnknownResolveException.invalid;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;

public record ScheduledUnknownResolveRequest(long fencingToken, String outcome, String reason) {
  private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .streamReadConstraints(StreamReadConstraints.builder().maxNumberLength(8192)
          .maxStringLength(8192).maxNestingDepth(8192).build()).build());
  private static final Set<String> FIELDS = Set.of("fencingToken", "outcome", "reason");
  public static long runId(String value) {
    if (value == null || !value.matches("[1-9][0-9]*")) throw invalid(INVALID_RUN_ID);
    try { return Long.parseLong(value); } catch (NumberFormatException e) { throw invalid(INVALID_RUN_ID); }
  }
  public static ScheduledUnknownResolveRequest parse(InputStream input) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    byte[] block = new byte[1024]; int count;
    while ((count = input.read(block)) != -1) {
      if (bytes.size() + count > 8192) throw invalid(BODY_TOO_LARGE);
      bytes.write(block, 0, count);
    }
    String source;
    try { source = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString(); }
    catch (CharacterCodingException e) { throw invalid(INVALID_JSON_BODY); }
    Map<String, JsonNode> fields = new HashMap<>();
    try (JsonParser parser = JSON.createParser(source)) {
      if (parser.nextToken() != JsonToken.START_OBJECT) throw invalid(INVALID_JSON_BODY);
      while (parser.nextToken() != JsonToken.END_OBJECT) {
        if (parser.currentToken() != JsonToken.FIELD_NAME) throw invalid(INVALID_JSON_BODY);
        String name = parser.currentName();
        if (!FIELDS.contains(name)) throw invalid(UNKNOWN_FIELD);
        if (fields.containsKey(name)) throw invalid(DUPLICATE_FIELD);
        if (parser.nextToken() == null) throw invalid(INVALID_JSON_BODY);
        fields.put(name, JSON.readTree(parser));
      }
      if (parser.nextToken() != null) throw invalid(INVALID_JSON_BODY);
    } catch (JsonProcessingException e) {
      if (e instanceof JsonParseException && e.getOriginalMessage().startsWith("Duplicate field ")) throw invalid(DUPLICATE_FIELD);
      throw invalid(INVALID_JSON_BODY);
    }
    JsonNode token = fields.get("fencingToken");
    if (token == null || token.isNull()) throw invalid(TOKEN_REQUIRED);
    if (!token.isIntegralNumber()) throw invalid(TOKEN_TYPE);
    if (!token.canConvertToLong() || token.longValue() <= 0) throw invalid(TOKEN_RANGE);
    JsonNode outcome = fields.get("outcome");
    if (outcome == null || outcome.isNull()) throw invalid(OUTCOME_REQUIRED);
    if (!outcome.isTextual() || !Set.of("SUCCEEDED", "FAILED", "CANCELLED", "CANCELLED_WITH_CHILD").contains(outcome.textValue())) throw invalid(OUTCOME_INVALID);
    JsonNode reason = fields.get("reason");
    if (reason == null || reason.isNull()) throw invalid(REASON_REQUIRED);
    if (!reason.isTextual()) throw invalid(REASON_INVALID);
    validateReason(reason.textValue());
    return new ScheduledUnknownResolveRequest(token.longValue(), outcome.textValue(), reason.textValue());
  }
  public static void validateReason(String text) {
    if (text == null) throw invalid(REASON_REQUIRED);
    if (text.length() > 300) throw invalid(REASON_TOO_LONG);
    if (text.isEmpty() || text.equalsIgnoreCase("null") || space(text.codePointAt(0)) || space(text.codePointBefore(text.length()))) throw invalid(REASON_INVALID);
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isISOControl(c)) throw invalid(REASON_INVALID);
      if (Character.isHighSurrogate(c)) {
        if (++i == text.length() || !Character.isLowSurrogate(text.charAt(i))) throw invalid(REASON_INVALID);
      } else if (Character.isLowSurrogate(c)) throw invalid(REASON_INVALID);
    }
  }
  private static boolean space(int c) { return Character.isWhitespace(c) || Character.isSpaceChar(c); }
}
