package com.gmweb.approvaltarget.config;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** Internal encoding only; callers must first validate the entire tenant configuration. */
public final class ApprovalConfigFingerprint {
  private ApprovalConfigFingerprint() {}

  public record Candidate(long tenantId, long userId, String targetRef, String channel,
      String endpoint, String host, int port, String authMode, String authProtocol,
      String secretRef, String secretVersion, String proofRef, String proofVersion,
      String networkPolicyRef, String networkPolicyVersion) {
    @Override public String toString() { return "Candidate"; }
  }

  public static String compute(long tenantId, boolean enabled, String revision, List<Candidate> values) {
    try {
      if (values == null || values.size() > 100) throw new ConfigValueException();
      List<Candidate> sorted = new ArrayList<>();
      for (Candidate candidate : values) {
        if (sorted.size() >= 100 || candidate == null) throw new ConfigValueException();
        sorted.add(candidate);
      }
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update("gmweb-target-fingerprint-v1".getBytes(StandardCharsets.US_ASCII));
      field(digest, "1");
      field(digest, Long.toString(tenantId));
      field(digest, Boolean.toString(enabled));
      field(digest, revision);
      field(digest, Integer.toString(sorted.size()));
      sorted.sort((a, b) -> Arrays.compareUnsigned(utf8(a.targetRef()), utf8(b.targetRef())));
      for (Candidate c : sorted) {
        field(digest, Long.toString(c.tenantId()));
        field(digest, Long.toString(c.userId()));
        field(digest, c.targetRef());
        field(digest, c.channel());
        field(digest, c.endpoint());
        field(digest, c.host());
        field(digest, Integer.toString(c.port()));
        field(digest, c.authMode());
        field(digest, c.authProtocol());
        field(digest, c.secretRef());
        field(digest, c.secretVersion());
        field(digest, c.proofRef());
        field(digest, c.proofVersion());
        field(digest, c.networkPolicyRef());
        field(digest, c.networkPolicyVersion());
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException | RuntimeException failure) {
      throw new ConfigValueException();
    }
  }

  private static void field(MessageDigest digest, String value) {
    byte[] bytes = utf8(value);
    digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
    digest.update(bytes);
  }

  private static byte[] utf8(String value) {
    try {
      ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
          .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
          .encode(CharBuffer.wrap(value));
      byte[] bytes = new byte[encoded.remaining()];
      encoded.get(bytes);
      return bytes;
    } catch (CharacterCodingException failure) {
      throw new ConfigValueException();
    }
  }
}
