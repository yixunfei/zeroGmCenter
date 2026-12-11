package com.gmweb.approvaltarget.config;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import static com.gmweb.approvaltarget.config.ApprovalConfigValues.*;

/** Decodes an untrusted GMC1 semantic payload; successful decoding is not authentication. */
public final class ApprovalConfigDecoder {
  private ApprovalConfigDecoder() {}
  record Manifest(String scopeId, boolean present, Set<String> tombstones) {
    @Override public String toString() { return "ConfigManifest"; }
  }

  public static DecodedPublication decode(byte[] frozenSemanticPayload) {
    if (frozenSemanticPayload == null || frozenSemanticPayload.length > ApprovalConfigYaml.MAX_BYTES)
      throw new ConfigUnavailableException();
    // The only copy of caller-owned bytes; no returned object retains this array.
    byte[] frozen = frozenSemanticPayload.clone();
    try {
      ByteBuffer in = ByteBuffer.wrap(frozen);
      if (in.remaining() < 8 || in.get() != 'G' || in.get() != 'M' || in.get() != 'C' || in.get() != '1')
        throw new ConfigUnavailableException();
      long count = u32(in);
      if (count < 1 || count > 64) throw new ConfigUnavailableException();
      Map<Long, Manifest> manifest = new LinkedHashMap<>();
      long last = 0;
      for (int i = 0; i < count; i++) {
        if (in.remaining() < 8) throw new ConfigUnavailableException();
        long id = in.getLong();
        if (id <= last) throw new ConfigUnavailableException();
        last = id;
        String scope = text(in, 512);
        if (in.remaining() < 2 || in.get() != 1) throw new ConfigUnavailableException();
        byte state = in.get();
        if (state != 0 && state != 1) throw new ConfigUnavailableException();
        long deleted = u32(in);
        if (deleted > 100 || (state == 0 && deleted != 0)) throw new ConfigUnavailableException();
        Set<String> tombstones = new LinkedHashSet<>();
        int previousStart = -1, previousLength = 0;
        for (int j = 0; j < deleted; j++) {
          long length = length(in, 512);
          int start = in.position();
          if (previousStart >= 0 && compare(frozen, previousStart, previousLength, start, (int) length) >= 0)
            throw new ConfigUnavailableException();
          String ref = decodeText(in, (int) length, 128);
          if (!tombstones.add(ref)) throw new ConfigUnavailableException();
          previousStart = start; previousLength = (int) length;
        }
        manifest.put(id, new Manifest(scope, state == 1, Set.copyOf(tombstones)));
      }
      long bodyLength = length(in, ApprovalConfigYaml.MAX_BYTES);
      if (bodyLength != in.remaining()) throw new ConfigUnavailableException();
      String yaml = strictUtf8(in, (int) bodyLength);
      return ApprovalConfigProjection.project(manifest, yaml);
    } catch (RuntimeException ignored) {
      throw new ConfigUnavailableException();
    }
  }

  private static String text(ByteBuffer in, int maxChars) {
    long length = length(in, maxChars * 4);
    return decodeText(in, (int) length, maxChars);
  }
  private static String decodeText(ByteBuffer in, int length, int maxChars) {
    String value = strictUtf8(in, length);
    return ApprovalConfigValidation.text(value, maxChars);
  }
  private static String strictUtf8(ByteBuffer in, int length) {
    try {
      ByteBuffer view = in.slice();
      view.limit(length);
      String value = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT).decode(view).toString();
      in.position(in.position() + length);
      return value;
    } catch (java.nio.charset.CharacterCodingException ignored) { throw new ConfigUnavailableException(); }
  }
  private static long u32(ByteBuffer in) {
    if (in.remaining() < 4) throw new ConfigUnavailableException();
    return Integer.toUnsignedLong(in.getInt());
  }
  private static long length(ByteBuffer in, int max) {
    long size = u32(in);
    if (size > max || size > in.remaining()) throw new ConfigUnavailableException();
    return size;
  }
  private static int compare(byte[] b, int a, int alen, int c, int clen) {
    for (int i = 0; i < Math.min(alen, clen); i++) {
      int diff = Byte.toUnsignedInt(b[a + i]) - Byte.toUnsignedInt(b[c + i]);
      if (diff != 0) return diff;
    }
    return Integer.compare(alen, clen);
  }
}
