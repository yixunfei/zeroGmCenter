package com.gmweb.routing;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.gmweb.routing.JoinContract.JoinInputRef;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinContract.JoinType;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;

/** Accepts only the join's explicit saved-query references and their logical key fields. */
final class JoinRequestDecoder {
  private static final int MAX_REQUEST_BYTES = 16_384;
  private final ObjectReader treeReader;

  JoinRequestDecoder(ObjectMapper mapper) {
    treeReader = mapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
        DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  }

  JoinRequest read(InputStream input) {
    try {
      byte[] bytes = input.readNBytes(MAX_REQUEST_BYTES + 1);
      if (bytes.length > MAX_REQUEST_BYTES) return null;
      JsonNode body = treeReader.readValue(bytes);
      if (body == null || !body.isObject() || body.size() != 4) return null;
      JoinType joinType = switch (body.path("joinType").asText()) {
        case "INNER" -> JoinType.INNER;
        case "LEFT" -> JoinType.LEFT;
        default -> null;
      };
      JsonNode limit = body.path("outputLimit");
      if (joinType == null || !limit.isIntegralNumber() || !limit.canConvertToInt()) return null;
      return new JoinRequest(joinType, input(body.path("left")), input(body.path("right")), limit.intValue());
    } catch (IOException invalid) {
      return null;
    }
  }

  private static JoinInputRef input(JsonNode side) {
    if (!side.isObject() || side.size() != 3) return null;
    JsonNode id = side.path("questionId");
    JsonNode version = side.path("questionVersion");
    JsonNode keys = side.path("keyFields");
    if (!id.isIntegralNumber() || !id.canConvertToLong() || !version.isIntegralNumber() || !version.canConvertToLong()
        || !keys.isArray() || keys.size() > JoinContract.MAX_KEY_FIELDS) return null;
    var fields = new ArrayList<String>(keys.size());
    for (JsonNode key : keys) {
      if (!key.isTextual()) return null;
      fields.add(key.textValue());
    }
    return new JoinInputRef(id.longValue(), version.longValue(), fields);
  }
}
