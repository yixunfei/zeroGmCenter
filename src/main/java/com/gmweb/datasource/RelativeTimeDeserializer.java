package com.gmweb.datasource;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

final class RelativeTimeDeserializer extends StdDeserializer<RelativeTime> {
  RelativeTimeDeserializer() { super(RelativeTime.class); }

  @Override public RelativeTime deserialize(JsonParser parser, DeserializationContext context) throws IOException {
    if (!parser.isExpectedStartObjectToken()) return invalid(context);
    RelativeTime.Mode mode = null;
    TimeBucket.Unit unit = null;
    int amount = 0;
    String zone = null;
    Set<String> seen = new HashSet<>();
    for (JsonToken token = parser.nextToken(); token != JsonToken.END_OBJECT; token = parser.nextToken()) {
      if (token != JsonToken.FIELD_NAME || !seen.add(parser.currentName())) return invalid(context);
      String key = parser.currentName();
      token = parser.nextToken();
      if ("amount".equals(key)) {
        if (token != JsonToken.VALUE_NUMBER_INT) return invalid(context);
        amount = parser.getIntValue();
      } else {
        if (token != JsonToken.VALUE_STRING || parser.getTextLength() > 64) return invalid(context);
        switch (key) {
          case "mode" -> mode = context.readValue(parser, RelativeTime.Mode.class);
          case "unit" -> unit = context.readValue(parser, TimeBucket.Unit.class);
          case "timeZone" -> zone = parser.getText();
          default -> { return invalid(context); }
        }
      }
    }
    try { return new RelativeTime(mode, unit, amount, zone); }
    catch (IllegalArgumentException failure) {
      return context.reportInputMismatch(RelativeTime.class, failure.getMessage());
    }
  }

  private RelativeTime invalid(DeserializationContext context) throws IOException {
    return context.reportInputMismatch(RelativeTime.class, "相对时间条件的属性无效或重复");
  }
}
