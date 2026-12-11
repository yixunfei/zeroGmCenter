package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ScheduledUnknownResolveRequestTest {
  private ScheduledUnknownResolveRequest parse(String text) throws IOException {
    return ScheduledUnknownResolveRequest.parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
  }
  private void rejects(String text, String reason) {
    assertThatThrownBy(() -> parse(text)).isInstanceOfSatisfying(ScheduledUnknownResolveException.class,
        e -> assertThat(e.reason().name()).isEqualTo(reason));
  }
  @Test void acceptsPreservedReasonAndMaximumToken() throws Exception {
    var result = parse("{\"fencingToken\":9223372036854775807,\"outcome\":\"SUCCEEDED\",\"reason\":\"checked  child\"}");
    assertThat(result.fencingToken()).isEqualTo(Long.MAX_VALUE);
    assertThat(result.reason()).isEqualTo("checked  child");
  }
  @Test void structurePrecedesMissingValuesAndDuplicatesAreRejected() {
    rejects("{\"actor\":null}", "UNKNOWN_FIELD");
    rejects("{\"reason\":\"a\",\"reason\":\"b\"}", "DUPLICATE_FIELD");
    for (String text : new String[]{"", "[]", "null", "{} {}", "{", "true"}) rejects(text, "INVALID_JSON_BODY");
  }
  @Test void tokenAndReasonValidation() {
    String pattern = "{\"fencingToken\":%s,\"outcome\":\"FAILED\",\"reason\":%s}";
    for (String token : new String[]{"1.0", "1e0", "true", "\"1\"", "[]"}) rejects(pattern.formatted(token,"\"ok\""), "TOKEN_TYPE");
    for (String token : new String[]{"0", "-1", "9223372036854775808"}) rejects(pattern.formatted(token,"\"ok\""), "TOKEN_RANGE");
    for (String reason : new String[]{"\"NuLl\"", "\" \"", "\"a\\n\"", "\"\\uD800\"", "123"}) rejects(pattern.formatted("1", reason), "REASON_INVALID");
    rejects(pattern.formatted("1", "\"" + "a".repeat(301) + "\""), "REASON_TOO_LONG");
  }
  @Test void boundsAndInvalidUtf8() {
    rejects(" ".repeat(8193), "BODY_TOO_LARGE");
    assertThatThrownBy(() -> ScheduledUnknownResolveRequest.parse(new ByteArrayInputStream(new byte[]{(byte)0xc0})))
        .isInstanceOfSatisfying(ScheduledUnknownResolveException.class, e -> assertThat(e.reason().name()).isEqualTo("INVALID_JSON_BODY"));
    for (String id : new String[]{"0", "01", "+1", " 1", "9223372036854775808"})
      assertThatThrownBy(() -> ScheduledUnknownResolveRequest.runId(id)).isInstanceOf(ScheduledUnknownResolveException.class);
  }
  @Test void requiredFieldsUnicodeAndBoundedHugeInteger() throws Exception {
    rejects("{}","TOKEN_REQUIRED");rejects("{\"fencingToken\":null}","TOKEN_REQUIRED");
    rejects("{\"fencingToken\":1}","OUTCOME_REQUIRED");
    rejects("{\"fencingToken\":1,\"outcome\":\"failed\"}","OUTCOME_INVALID");
    rejects("{\"fencingToken\":1,\"outcome\":\"FAILED\"}","REASON_REQUIRED");
    rejects("{\"fencingToken\":"+"9".repeat(2000)+"}","TOKEN_RANGE");
    rejects("{\"fencingToken\":{\"x\":1,\"x\":2}}","DUPLICATE_FIELD");
    String format="{\"fencingToken\":1,\"outcome\":\"FAILED\",\"reason\":%s}";
    for(String value:new String[]{"\"\\u00a0x\"","\"x\\u2007\"","\"\\uDC00\"","\"\\u0000\""}) rejects(format.formatted(value),"REASON_INVALID");
    String maximum="a".repeat(298)+new String(Character.toChars(0x1F600));
    assertThat(parse(format.formatted("\""+maximum+"\"")).reason()).hasSize(300);
  }

}
