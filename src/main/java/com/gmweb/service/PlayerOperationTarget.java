package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class PlayerOperationTarget {
  private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private PlayerOperationTarget() {}

  static String digest(String id) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(id.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** H2 implementation of the generated MySQL column. Invalid historical payloads stay unindexed. */
  public static String fromRequest(String executorKind, String payload) {
    if (payload == null || !supportsKind(executorKind)) return null;
    try {
      var request = JSON.readTree(payload);
      var id = request == null ? null : request.get("characterId");
      if (id == null || !id.isTextual() || id.textValue().isEmpty() || id.textValue().length() > 100) return null;
      return digest(id.textValue());
    } catch (JsonProcessingException invalid) {
      return null;
    }
  }

  static boolean supportsKind(String executorKind) {
    return PlayerModerationTarget.forKind(executorKind) != null || PlayerItemGrantCommand.KIND.equals(executorKind);
  }
}
