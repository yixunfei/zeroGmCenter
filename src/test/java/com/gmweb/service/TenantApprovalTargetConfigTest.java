package com.gmweb.service;

import static com.gmweb.service.UnverifiedApprovalTarget.Error;
import static com.gmweb.service.UnverifiedApprovalTarget.Status;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.parser.ParserImpl;
import org.yaml.snakeyaml.reader.StreamReader;

class TenantApprovalTargetConfigTest {
  static String target(long tenant, long user, String ref, String host, String channel) {
    return "      '" + ref + "':\n"
        + "        tenantId: " + tenant + "\n        userId: " + user + "\n"
        + "        targetRef: '" + ref + "'\n        channel: " + channel + "\n"
        + "        endpoint: 'https://" + host + "/hook'\n        allowedHost: '" + host + "'\n"
        + "        secretRef: 'secret-a'\n        secretVersion: 's1'\n"
        + "        authMode: BEARER\n        authProtocol: BEARER_V1\n"
        + "        ownershipProofRef: 'proof-a'\n        ownershipProofVersion: 'p1'\n"
        + "        networkPolicyRef: 'network-a'\n        networkPolicyVersion: 'n1'\n";
  }
  static String tenant(long id, boolean enabled, String revision, String targets) {
    return "  '" + id + "':\n    enabled: " + enabled + "\n    revision: '" + revision
        + "'\n    targets:" + (targets.isEmpty() ? " {}\n" : "\n" + targets);
  }
  static String document(String tenants) { return "schemaVersion: 1\ntenants:\n" + tenants; }
  static String one(String revision) {
    return document(tenant(42, true, revision,
        target(42, 7, "target-a", "notify.example.invalid", "PRIVATE_WEBHOOK")));
  }
  static InputStream stream(String text) { return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)); }
  static TenantApprovalTargetConfigLoader.Parsed parse(String text) {
    return new TenantApprovalTargetConfigLoader().read(stream(text));
  }
  static UnverifiedApprovalTarget.View view(String text, long id) {
    var parsed = parse(text);
    return new UnverifiedApprovalTarget.State(parsed.error(), parsed.tenants()).tenant(id);
  }

  @Test void validRawTwoTenantsDisabledAndPublicFingerprintVector() {
    var registry = new TenantApprovalTargetRegistry("");
    assertEquals(Status.INVALID, registry.capture().tenant(42).status());
    String second = tenant(43, false, "rev-2", target(43, 8, "target-b", "im.example.invalid", "PRIVATE_IM"));
    var state = registry.replace(stream(one("rev-1") + second));
    var a = state.tenant(42).tenant();
    assertEquals(Status.CANDIDATES, state.tenant(42).status());
    assertEquals(Status.DISABLED, state.tenant(43).status());
    assertNull(state.tenant(43).tenant());
    assertEquals("0dc58449c71ddaefa4d70c08271caf797679a27f6e318bc511f7172170eab705", a.fingerprint());
    var target = a.target("target-a");
    assertEquals("BEARER_V1", target.authProtocol());
    assertTrue(target.hasSameIdentity(42, 7, "target-a", "PRIVATE_WEBHOOK"));
    assertFalse(target.hasSameIdentity(43, 7, "target-a", "PRIVATE_WEBHOOK"));
    assertFalse(target.hasSameIdentity(42, 8, "target-a", "PRIVATE_WEBHOOK"));
    assertFalse(target.hasSameIdentity(42, 7, "other", "PRIVATE_WEBHOOK"));
    assertFalse(target.hasSameIdentity(42, 7, "target-a", "PRIVATE_IM"));
    var both = view(one("rev-1") + second.replace("enabled: false", "enabled: true"), 43);
    assertEquals("PRIVATE_IM", both.tenant().target("target-b").channel());
    assertEquals("BEARER", both.tenant().target("target-b").authMode());
    assertEquals(Status.INVALID, state.tenant(999).status());
  }

  @Test void explicitAuthenticationAndStrictTypesFailClosed() {
    String good = one("rev-1");
    for (String bad : new String[] {
        good.replace("        authMode: BEARER\n", ""),
        good.replace("        authProtocol: BEARER_V1\n", ""),
        good.replace("authMode: BEARER", "authMode: HMAC"),
        good.replace("authProtocol: BEARER_V1", "authProtocol: HMAC_V1"),
        good.replace("authMode: BEARER", "authMode: bearer"),
        good.replace("authMode: BEARER", "authMode: BEARER\n        authMode: HMAC"),
        good.replace("authMode: BEARER", "authMode: HMAC\n        authMode: BEARER"),
        good.replace("authMode: BEARER", "hmacKey: fake\n        authMode: BEARER"),
        good.replace("enabled: true", "enabled: 'true'"),
        good.replace("schemaVersion: 1", "schemaVersion: '1'"),
        good.replace("userId: 7", "userId: 7.0"),
        good.replace("userId: 7", "userId: '7'"),
        good.replace("tenantId: 42", "tenantId: '42'"),
        good.replace("'42':", "42:"),
        good.replace("secretVersion: 's1'", "secretVersion: 1") }) {
      assertEquals(Status.INVALID, view(bad, 42).status());
    }
    assertEquals(Status.CANDIDATES, view(good.replace("userId: 7", "userId: 9223372036854775807"), 42).status());
  }

  @Test void identitiesDuplicatesAndConflictScope() {
    String good = one("rev-1");
    for (String bad : new String[] {
        good.replace("tenantId: 42", "tenantId: 43"),
        good.replace("userId: 7", "userId: 0"),
        good.replace("userId: 7", "userId: 9223372036854775808"),
        good.replace("userId: 7", "userId: '07'"),
        good.replace("targetRef: 'target-a'", "targetRef: 'other'"),
        good.replace("channel: PRIVATE_WEBHOOK", "channel: PRIVATE_im"),
        good.replace("revision: 'rev-1'", "revision: 'rev-1'\n    revision: 'rev-2'"),
        good.replace("revision: 'rev-1'", "revision: 'rev-2'\n    revision: 'rev-1'"),
        good + tenant(42, true, "other", ""),
        good + tenant(42, true, "other", "").replace("'42':", "'042':") }) {
      assertEquals(Status.INVALID, view(bad, 42).status());
    }
    String sameTenant = document(tenant(42, true, "v1",
        target(42, 7, "a", "shared.example.invalid", "PRIVATE_IM")
        + target(42, 8, "b", "shared.example.invalid", "PRIVATE_WEBHOOK")
            .replace("https://shared.example.invalid/hook", "HTTPS://SHARED.example.invalid:443/hook")));
    assertEquals(Error.CONFLICT, view(sameTenant, 42).error());
    String across = document(tenant(42, true, "v1", target(42, 7, "a", "shared.example.invalid", "PRIVATE_IM"))
        + tenant(43, true, "v2", target(43, 8, "b", "shared.example.invalid", "PRIVATE_IM")));
    assertEquals(Error.CONFLICT, parse(across).error());
    String sameRef = document(tenant(42, true, "v1", target(42, 7, "a", "first.example.invalid", "PRIVATE_IM"))
        + tenant(43, true, "v2", target(43, 8, "a", "second.example.invalid", "PRIVATE_IM")));
    assertEquals(Error.CONFLICT, parse(sameRef).error());
    // An unrelated tenant with a malformed auth field can still be indexed and isolated.
    String isolated = one("rev-1").replace("authMode: BEARER", "authMode: HMAC")
        + tenant(43, true, "v2", target(43, 8, "b", "other.example.invalid", "PRIVATE_IM"));
    assertEquals(Status.INVALID, view(isolated, 42).status());
    assertEquals(Status.CANDIDATES, view(isolated, 43).status());
    // Invalid auth must not hide an otherwise recognizable cross-tenant conflict.
    assertEquals(Error.CONFLICT, parse(across.replaceFirst("authMode: BEARER", "authMode: HMAC")).error());
  }

  @Test void rejectsYamlHazardsAndUnattributableInput() {
    String good = one("rev-1");
    for (String bad : new String[] {
        good.replace("revision: 'rev-1'", "revision: &r 'rev-1'"),
        good.replace("revision: 'rev-1'", "revision: !!str 'rev-1'"),
        good.replace("revision: 'rev-1'", "revision: *missing"),
        good.replace("    targets:", "    <<: {}\n    targets:"),
        "%YAML 1.1\n---\n" + good, good + "---\n{}\n", good + "unexpected: {}\n",
        good.replace("'42':", "'not-a-tenant':") }) {
      assertEquals(Status.INVALID, view(bad, 42).status());
    }
    byte[] malformed = {(byte) 0xc3, (byte) 0x28};
    assertEquals(Error.INPUT_INVALID, new TenantApprovalTargetConfigLoader()
        .read(new ByteArrayInputStream(malformed)).error());
  }

  @Test void decodedUnicodeIsValidatedForFieldsKeysAndTenantIsolation() {
    String good = one("v1");
    String high = "\"" + "\\uD800" + "\"";
    for (String bad : new String[] {
        good.replace("'secret-a'", high),
        good.replace("'secret-a'", "\"" + "\\uDC00" + "\""),
        good.replace("'secret-a'", "\"" + "\\uDC00\\uD800" + "\""),
        good.replace("'secret-a'", "\"pre" + "\\uD800" + "post\""),
        good.replace("'secret-a'", "\"" + "\\uD800A" + "\""),
        good.replace("'v1'", high),
        good.replace("'s1'", high),
        good.replace("'proof-a'", high),
        good.replace("'p1'", high),
        good.replace("'network-a'", high),
        good.replace("'n1'", high),
        good.replace("'target-a'", high),
        good.replace("channel: PRIVATE_WEBHOOK", "channel: " + high),
        good.replace("'notify.example.invalid'", high),
        good.replace("'https://notify.example.invalid/hook'", high),
        good.replace("secretRef:", high + ":"),
        good.replace("'42':", high + ":") }) {
      var result = view(bad, 42);
      assertEquals(Status.INVALID, result.status());
      assertNull(result.tenant());
    }
    String other = tenant(43, true, "v1", target(43, 8, "other", "other.example.invalid", "PRIVATE_IM"));
    var isolated = parse(good.replace("'secret-a'", high) + other);
    var state = new UnverifiedApprovalTarget.State(isolated.error(), isolated.tenants());
    assertEquals(Status.INVALID, state.tenant(42).status());
    assertEquals(Status.CANDIDATES, state.tenant(43).status());
    // An ambiguous target identity cannot safely be attributed in a multi-tenant file.
    assertEquals(Status.INVALID, view(good.replace("'target-a'", high) + other, 43).status());

    for (String valid : new String[] {"\"" + "\\uD83D\\uDE00" + "\"",
        "\"" + "\\U0001F600" + "\"", "\"caf" + "\\u00E9" + "\""}) {
      assertEquals(Status.CANDIDATES, view(good.replace("'secret-a'", valid), 42).status());
    }
    assertEquals("\uD83D\uDE00", view(good.replace("'secret-a'", "\"" + "\\uD83D\\uDE00" + "\""), 42)
        .tenant().target("target-a").secretRef());
  }

  @Test void boundedBytesScalarsDepthEventsAndEntries() {
    String base = one("rev-1");
    String exact = base + "#" + "x".repeat(TenantApprovalTargetConfigLoader.MAX_BYTES - base.length() - 1);
    assertEquals(Status.CANDIDATES, view(exact, 42).status());
    assertEquals(Error.INPUT_BUDGET, parse(exact + "x").error());
    class Endless extends InputStream {
      int bytes;
      @Override public int read() { bytes++; return 'x'; }
      @Override public int read(byte[] b, int off, int len) { java.util.Arrays.fill(b, off, off + len, (byte) 'x'); bytes += len; return len; }
    }
    var endless = new Endless();
    assertEquals(Error.INPUT_BUDGET, new TenantApprovalTargetConfigLoader().read(endless).error());
    assertEquals(TenantApprovalTargetConfigLoader.MAX_BYTES + 1, endless.bytes);
    assertEquals(Error.INPUT_INVALID, parse("schemaVersion: 1\ntenants: {}\n" + "x".repeat(512) + ": x\n").error());
    assertEquals(Error.INPUT_BUDGET, parse("schemaVersion: 1\ntenants: {}\n" + "x".repeat(513) + ": x\n").error());
    assertEquals(Error.INPUT_INVALID, parse("schemaVersion: 1\ntenants: " + "[".repeat(7) + "0" + "]".repeat(7)).error());
    assertEquals(Error.INPUT_BUDGET, parse("schemaVersion: 1\ntenants: " + "[".repeat(8) + "0" + "]".repeat(8)).error());
    String prefix = "schemaVersion: 1\ntenants: [", suffix = "]\n";
    int overhead = eventCount(prefix + suffix);
    int n = TenantApprovalTargetConfigLoader.MAX_EVENTS - overhead;
    String atLimit = prefix + "x,".repeat(n - 1) + "x" + suffix;
    assertEquals(TenantApprovalTargetConfigLoader.MAX_EVENTS, eventCount(atLimit));
    assertEquals(Error.INPUT_INVALID, parse(atLimit).error());
    assertEquals(Error.INPUT_BUDGET, parse(prefix + "x,".repeat(n) + "x" + suffix).error());
    StringBuilder tenants = new StringBuilder();
    for (int i = 1; i <= 64; i++) tenants.append(tenant(i, false, "v1", ""));
    assertEquals(Error.NONE, parse(document(tenants.toString())).error());
    tenants.append(tenant(65, false, "v1", ""));
    assertEquals(Error.INPUT_BUDGET, parse(document(tenants.toString())).error());
    StringBuilder targets = new StringBuilder();
    for (int i = 0; i < 100; i++) targets.append(target(42, 7, "t" + i, "same.example.invalid", "PRIVATE_IM"));
    assertEquals(Status.CANDIDATES, view(document(tenant(42, true, "v1", targets.toString())), 42).status());
    targets.append(target(42, 7, "t100", "same.example.invalid", "PRIVATE_IM"));
    assertEquals(Status.INVALID, view(document(tenant(42, true, "v1", targets.toString())), 42).status());
  }

  private static int eventCount(String yaml) {
    var parser = new ParserImpl(new StreamReader(new StringReader(yaml)), new LoaderOptions());
    int n = 0; while (parser.getEvent() != null) n++; return n;
  }

  @Test void fieldAndHostLengthBoundaries() {
    String good = one("rev-1");
    assertEquals(Status.CANDIDATES, view(good.replace("rev-1", "v".repeat(64)), 42).status());
    assertEquals(Status.INVALID, view(good.replace("rev-1", "v".repeat(65)), 42).status());
    assertEquals(Status.CANDIDATES, view(good.replace("target-a", "r".repeat(128)), 42).status());
    assertEquals(Status.INVALID, view(good.replace("target-a", "r".repeat(129)), 42).status());
    String host253 = "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(61);
    assertEquals(253, host253.length());
    assertEquals(Status.CANDIDATES, view(good.replace("notify.example.invalid", host253), 42).status());
    assertEquals(Status.INVALID, view(good.replace("notify.example.invalid", host253 + "d"), 42).status());
    String prefix = "https://notify.example.invalid/";
    String endpoint512 = prefix + "a".repeat(512 - prefix.length());
    assertEquals(Status.CANDIDATES, view(good.replace("https://notify.example.invalid/hook", endpoint512), 42).status());
    assertEquals(Error.INPUT_BUDGET, parse(good.replace("https://notify.example.invalid/hook", endpoint512 + "a")).error());
    assertEquals(Status.INVALID, view(good.replace("target-a", "e\u0301"), 42).status());
  }

  @Test void uriSyntaxCanonicalizationAndAmbiguousInputs() {
    String good = one("rev-1");
    String original = "https://notify.example.invalid/hook";
    String legal = good.replace(original, "HTTPS://BÜCHER.example.:443/a%2fb?q=%3d")
        .replace("allowedHost: 'notify.example.invalid'", "allowedHost: 'xn--bcher-kva.example'");
    var candidate = view(legal, 42).tenant().target("target-a");
    assertEquals("https://xn--bcher-kva.example/a%2Fb?q=%3D", candidate.canonicalEndpoint());
    assertEquals(443, candidate.port());
    String port = good.replace(original, "https://notify.example.invalid:8443");
    assertEquals("https://notify.example.invalid:8443/", view(port, 42).tenant()
        .target("target-a").canonicalEndpoint());
    for (String url : new String[] {"http://notify.example.invalid/hook", "https://u@notify.example.invalid/hook",
        "https://notify.example.invalid/hook#x", "https://127.0.0.1/hook", "https://2130706433/hook",
        "https://0x7f.1/hook", "https://0177.0.0.1/hook", "https://[::1]/hook",
        "https://notify.example.invalid:0/hook", "https://notify.example.invalid:65536/hook",
        "https://notify.example.invalid:0443/hook", "https://notify.example.invalid/%2e%2e/a",
        "https://notify.example.invalid/%7e", "https://notify.example.invalid/%0a",
        "https://notify.example.invalid/%5c", "https://notify.example.invalid/a\\b",
        "https://notify.example.invalid/a/../b", "https://notify.example.invalid/%zz",
        "https://notify..example.invalid/", "https://xn--.example/", "https://notify.example.invalid../" }) {
      assertEquals(Status.INVALID, view(good.replace(original, url), 42).status());
    }
    assertEquals(Status.INVALID, view(good.replace("allowedHost: 'notify.example.invalid'",
        "allowedHost: 'other.example.invalid'"), 42).status());
    assertEquals(Status.INVALID, view(good.replace(original, "https://faß.de/hook")
        .replace("allowedHost: 'notify.example.invalid'", "allowedHost: 'fass.de'"), 42).status());
  }

  @Test void sensitiveValuesAreAbsentFromDiagnostics() {
    String doc = one("rev-1").replace("secret-a", "sensitive-ref-marker")
        .replace("notify.example.invalid", "sensitive-host-marker.invalid");
    var parsed = parse(doc);
    var state = new UnverifiedApprovalTarget.State(parsed.error(), parsed.tenants());
    var v = state.tenant(42);
    for (Object value : new Object[] {parsed, state, state.tenants().get(42L), v, v.tenant(),
        v.tenant().target("target-a")}) {
      assertFalse(value.toString().contains("sensitive"));
      assertFalse(value.toString().contains("target-a"));
      assertFalse(value.toString().contains(v.tenant().fingerprint()));
    }
    assertFalse(java.util.Arrays.stream(UnverifiedApprovalTarget.Tenant.class.getDeclaredMethods())
        .anyMatch(method -> java.util.Map.class.isAssignableFrom(method.getReturnType())));
    var failure = assertThrows(IllegalArgumentException.class,
        () -> TenantApprovalTargetUri.parse("https://sensitive-host-marker.invalid/#sensitive-ref-marker"));
    assertFalse(failure.toString().contains("sensitive"));
    assertNull(failure.getCause());
  }
}
