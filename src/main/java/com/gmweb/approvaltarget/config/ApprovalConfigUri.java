package com.gmweb.approvaltarget.config;

import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Pure syntax only: no resolution, address classification or outbound authorization. */
public final class ApprovalConfigUri {
  private static final Pattern LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
  private static final Pattern NUMERIC_END = Pattern.compile("(?:[0-9]+|0x[0-9a-f]*)");
  private ApprovalConfigUri() {}

  public record Canonical(String endpoint, String host, int port) {
    @Override public String toString() { return "ApprovalConfigUri.Canonical"; }
  }

  public static Canonical parse(String endpoint) {
    try {
      if (endpoint == null || endpoint.length() > 512 || endpoint.isEmpty()) throw invalid();
      for (int i = 0; i < endpoint.length(); i++) {
        char c = endpoint.charAt(i);
        if (c <= 0x20 || c == 0x7f || c == '\\' || Character.isISOControl(c)) throw invalid();
      }
      URI uri = new URI(endpoint);
      if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())
          || uri.getRawAuthority() == null || uri.getRawFragment() != null || uri.isOpaque())
        throw invalid();
      String authority = uri.getRawAuthority();
      if (authority.indexOf('@') >= 0 || authority.indexOf('[') >= 0
          || authority.indexOf(']') >= 0 || authority.indexOf('%') >= 0) throw invalid();
      int colon = authority.indexOf(':');
      if (colon != authority.lastIndexOf(':')) throw invalid();
      String host = host(colon < 0 ? authority : authority.substring(0, colon));
      int port = 443;
      if (colon >= 0) {
        String digits = authority.substring(colon + 1);
        if (!digits.matches("[1-9][0-9]{0,4}")) throw invalid();
        port = Integer.parseInt(digits);
        if (port > 65535) throw invalid();
      }
      String path = uri.getRawPath();
      if (path == null || path.isEmpty()) path = "/";
      if (!path.startsWith("/")) throw invalid();
      path = canonicalPart(path);
      for (String segment : path.split("/", -1))
        if (segment.equals(".") || segment.equals("..")) throw invalid();
      String query = uri.getRawQuery();
      if (query != null) query = canonicalPart(query);
      String value = "https://" + host + (port == 443 ? "" : ":" + port) + path
          + (query == null ? "" : "?" + query);
      if (value.length() > 512) throw invalid();
      return new Canonical(value, host, port);
    } catch (URISyntaxException | IllegalArgumentException | ConfigValueException failure) {
      throw invalid();
    }
  }

  public static String host(String input) {
    try {
      if (input == null || input.isEmpty() || input.indexOf('\u3002') >= 0
          || input.indexOf('\uff0e') >= 0 || input.indexOf('\uff61') >= 0) throw invalid();
      String name = input.endsWith(".") ? input.substring(0, input.length() - 1) : input;
      if (name.isEmpty() || name.endsWith(".") || !Normalizer.isNormalized(name, Normalizer.Form.NFC))
        throw invalid();
      String[] labels = name.split("\\.", -1);
      StringBuilder ascii = new StringBuilder();
      for (String label : labels) {
        if (label.isEmpty()) throw invalid();
        String lower = label.toLowerCase(Locale.ROOT);
        String encoded = IDN.toASCII(label, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        if (!LABEL.matcher(encoded).matches()) throw invalid();
        String decoded = IDN.toUnicode(encoded, IDN.USE_STD3_ASCII_RULES);
        if (encoded.startsWith("xn--") && decoded.equalsIgnoreCase(encoded)) throw invalid();
        if (!IDN.toASCII(decoded, IDN.USE_STD3_ASCII_RULES).equalsIgnoreCase(encoded)) throw invalid();
        if (!label.chars().allMatch(c -> c < 128)
            && !decoded.toLowerCase(Locale.ROOT).equals(lower)) throw invalid();
        if (ascii.length() > 0) ascii.append('.');
        ascii.append(encoded);
      }
      if (ascii.length() > 253 || NUMERIC_END.matcher(labels[labels.length - 1]
          .toLowerCase(Locale.ROOT)).matches()) throw invalid();
      return ascii.toString();
    } catch (IllegalArgumentException | ConfigValueException failure) {
      throw invalid();
    }
  }

  private static String canonicalPart(String value) {
    StringBuilder out = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < 0x21 || c > 0x7e || c == '\\') throw invalid();
      if (c != '%') { out.append(c); continue; }
      if (i + 2 >= value.length()) throw invalid();
      int hi = Character.digit(value.charAt(i + 1), 16), lo = Character.digit(value.charAt(i + 2), 16);
      if (hi < 0 || lo < 0) throw invalid();
      int b = hi * 16 + lo;
      if (b <= 0x20 || b == 0x7f || b == 0x5c || isUnreserved(b)) throw invalid();
      out.append('%').append("0123456789ABCDEF".charAt(hi)).append("0123456789ABCDEF".charAt(lo));
      i += 2;
    }
    return out.toString();
  }

  private static boolean isUnreserved(int b) {
    return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9'
        || b == '-' || b == '.' || b == '_' || b == '~';
  }

  private static ConfigValueException invalid() { return new ConfigValueException(); }
}
