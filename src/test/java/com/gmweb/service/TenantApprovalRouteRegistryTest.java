package com.gmweb.service;

import static com.gmweb.service.UnauthorisedApprovalRoute.Error;
import static com.gmweb.service.UnauthorisedApprovalRoute.Status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class TenantApprovalRouteRegistryTest {
  private final TenantApprovalRouteRegistry registry = new TenantApprovalRouteRegistry("");

  @Test
  void springDefaultIsDisabledAndConfiguredFileUsesTheRealLoader(@TempDir Path dir) throws IOException {
    var runner = new ApplicationContextRunner().withUserConfiguration(TenantApprovalRouteRegistry.class);
    runner.run(context -> {
      assertThat(context).hasNotFailed();
      assertThat(context.getBean(TenantApprovalRouteRegistry.class).current(1).status())
          .isEqualTo(Status.DISABLED);
    });
    Path file = dir.resolve("routes.yml");
    Files.writeString(file, oneTenant("v1", "private-11"));
    runner.withPropertyValues(TenantApprovalRouteRegistry.FILE_PROPERTY + "=" + file).run(context -> {
      assertThat(context).hasNotFailed();
      var snapshot = context.getBean(TenantApprovalRouteRegistry.class).current(1);
      assertThat(snapshot.status()).isEqualTo(Status.CANDIDATES);
      assertThat(snapshot.bindings().get(0).targetRef()).isEqualTo("private-11");
    });
    Files.writeString(file, "legacyApprovalEvents: [invalid, SHH_PRIVATE_INPUT]");
    runner.withPropertyValues(TenantApprovalRouteRegistry.FILE_PROPERTY + "=" + file).run(context -> {
      assertThat(context).hasNotFailed();
      assertThat(context.getBean(TenantApprovalRouteRegistry.class).current(1).status())
          .isEqualTo(Status.ROUTE_INVALID);
    });
    runner.withPropertyValues(TenantApprovalRouteRegistry.FILE_PROPERTY + "=" + dir.resolve("missing.yml"))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(TenantApprovalRouteRegistry.class).current(1).error())
              .isEqualTo(Error.LOAD_FAILED);
        });
  }

  @Test
  void bothSwitchesControlCandidatesAndNoRouteIsDistinct() {
    assertThat(registry.current(1).status()).isEqualTo(Status.DISABLED);
    assertThatThrownBy(() -> registry.current(0)).isInstanceOf(IllegalArgumentException.class);
    replace("legacyApprovalEvents: {enabled: false}\n");
    assertThat(registry.current(1).status()).isEqualTo(Status.DISABLED);
    replace(oneTenant("v1", "private-11").replace("      enabled: true", "      enabled: false"));
    assertThat(registry.current(1).status()).isEqualTo(Status.DISABLED);
    assertThat(registry.current(1).bindings()).isEmpty();
    replace(oneTenant("v2", "private-11").replaceFirst("enabled: true", "enabled: false"));
    assertThat(registry.current(1).globalEnabled()).isFalse();
    assertThat(registry.current(1).bindings()).isEmpty();
    replace(oneTenant("v2", "private-11"));
    assertThat(registry.current(1).status()).isEqualTo(Status.CANDIDATES);
    assertThat(registry.current(2).status()).isEqualTo(Status.NO_ROUTE);
    replace("legacyApprovalEvents: {enabled: true, tenants: {'1': {enabled: true, revision: v3, users: {}}}}\n");
    assertThat(registry.current(1).status()).isEqualTo(Status.NO_ROUTE);
  }

  @Test
  void sameReferenceRemainsInSeparateTenantNamespaces() {
    replace(twoTenants());
    var a = registry.current(1);
    var b = registry.current(2);
    assertThat(a.status()).isEqualTo(Status.CANDIDATES);
    assertThat(b.status()).isEqualTo(Status.CANDIDATES);
    assertThat(a.bindings().get(0).targetRef()).isEqualTo(b.bindings().get(0).targetRef());
    assertThat(a.bindings().get(0).tenantId()).isEqualTo(1);
    assertThat(b.bindings().get(0).tenantId()).isEqualTo(2);
    assertThat(a.bindings().get(0).userId()).isEqualTo(11);
    assertThat(b.bindings().get(0).userId()).isEqualTo(22);
  }

  @Test
  void hundredUsersAcceptedAndHundredOneInvalidatesWholeTenant() {
    replace(manyUsers(100));
    assertThat(registry.current(1).bindings()).hasSize(100);
    replace(manyUsers(101));
    assertThat(registry.current(1).status()).isEqualTo(Status.ROUTE_INVALID);
    assertThat(registry.current(1).error()).isEqualTo(Error.USER_LIMIT);
    assertThat(registry.current(1).bindings()).isEmpty();
    assertThat(registry.current(2).status()).isEqualTo(Status.CANDIDATES);
  }

  @Test
  void duplicateRawAndNormalisedKeysCloseTheAffectedTenant() {
    for (String tenants : new String[] {
        "'1': {enabled: true, revision: v1}\n    '1': {enabled: true, revision: v2}",
        "'01': {enabled: true, revision: v1}\n    '1': {enabled: true, revision: v2}",
        "'1': {enabled: true, revision: v1, users: {'11': {targetRef: a, channel: PRIVATE_IM}, '11': {targetRef: b, channel: PRIVATE_IM}}}",
        "'1': {enabled: true, revision: v1, users: {'011': {targetRef: a, channel: PRIVATE_IM}, '11': {targetRef: b, channel: PRIVATE_IM}}}",
        "'1': {enabled: true, revision: v1, users: {'11': {targetRef: a, channel: PRIVATE_IM}, '12': {targetRef: a, channel: PRIVATE_IM}}}",
        "'1': {enabled: true, enabled: true, revision: v1}",
        "'1': {enabled: true, revision: v1, users: {'11': {targetRef: a, targetRef: b, channel: PRIVATE_IM}}}"
    }) {
      var local = new TenantApprovalRouteRegistry("");
      load(local, "legacyApprovalEvents:\n  enabled: true\n  tenants:\n    " + tenants
          + "\n    '2': {enabled: true, revision: v1, users: {'22': {targetRef: shared, channel: PRIVATE_IM}}}\n");
      assertThat(local.current(1).status()).as(tenants).isEqualTo(Status.ROUTE_INVALID);
      assertThat(local.current(2).status()).isEqualTo(Status.CANDIDATES);
    }
  }

  @Test
  void rejectsUnknownPermissionsAddressesAndInvalidFieldsPerTenant() {
    for (String bad : new String[] {
        "role: ADMIN", "permissions: [approve]", "recipientGroup: admins", "url: nowhere",
        "secret: SHH_PRIVATE_INPUT", "unknown: x", "enabled: yes", "revision: ''",
        "users: {'0': {targetRef: a, channel: PRIVATE_IM}}",
        "users: {'-2': {targetRef: a, channel: PRIVATE_IM}}",
        "users: {'*': {targetRef: a, channel: PRIVATE_IM}}",
        "users: {'11': {targetRef: '', channel: PRIVATE_IM}}",
        "users: {'11': {targetRef: 'https://example.invalid/path', channel: PRIVATE_IM}}",
        "users: {'11': {targetRef: " + "a".repeat(129) + ", channel: PRIVATE_IM}}",
        "users: {'11': {targetRef: a, channel: PUBLIC_WEBHOOK}}",
        "users: {'11': {targetRef: a, channel: PRIVATE_IM, permissions: [approve]}}",
        "users: []"
    }) {
      var local = new TenantApprovalRouteRegistry("");
      String yaml = "legacyApprovalEvents:\n  enabled: true\n  tenants:\n    '1':\n"
          + "      enabled: true\n      revision: v1\n      " + bad + "\n"
          + "    '2': {enabled: true, revision: v1, users: {'22': {targetRef: shared, channel: PRIVATE_IM}}}\n";
      var result = load(local, yaml);
      assertThat(result.invalidTenants()).as(bad).containsKey(1L);
      assertThat(local.current(1).status()).as(bad).isEqualTo(Status.ROUTE_INVALID);
      assertThat(local.current(2).status()).isEqualTo(Status.CANDIDATES);
      assertThat(result.toString()).doesNotContain("SHH_PRIVATE_INPUT");
    }
  }

  @Test
  void missingOrMalformedRequiredValuesAndNonCanonicalBooleansAreRejected() {
    for (String tenant : new String[] {
        "{enabled: true}", "{enabled: yes, revision: v1}",
        "{enabled: true, revision: null}", "{enabled: true, revision: ''}",
        "{enabled: true, revision: v1, users: {'11': {targetRef: null, channel: PRIVATE_IM}}}",
        "{enabled: true, revision: v1, users: {'11': {targetRef: ref}}}"
    }) {
      var local = new TenantApprovalRouteRegistry("");
      load(local, "legacyApprovalEvents: {enabled: true, tenants: {'1': " + tenant + "}}");
      assertThat(local.current(1).status()).as(tenant).isEqualTo(Status.ROUTE_INVALID);
    }
  }

  @Test
  void unassignableTenantOrMalformedTopLevelClosesEveryRoute() {
    for (String invalid : new String[] {
        "legacyApprovalEvents: {enabled: true, tenants: {default: {revision: v1}}}",
        "legacyApprovalEvents: {enabled: true, tenants: {'*': {revision: v1}}}",
        "legacyApprovalEvents: {enabled: true, tenants: {'0': {revision: v1}}}",
        "legacyApprovalEvents: {enabled: true, tenants: {'-1': {revision: v1}}}",
        "legacyApprovalEvents: {enabled: true, role: ADMIN}",
        "legacyApprovalEvents: {enabled: true}\nlegacyApprovalEvents: {enabled: true}",
        "legacyApprovalEvents: {enabled: true, enabled: false}",
        "legacyApprovalEvents: [SHH_PRIVATE_INPUT]",
        "legacyApprovalEvents: {enabled: true}\n---\nlegacyApprovalEvents: {enabled: true}",
        "legacyApprovalEvents: {enabled: true, tenants: {"
    }) {
      var local = new TenantApprovalRouteRegistry("");
      load(local, twoTenants());
      var result = load(local, invalid);
      assertThat(result.error()).as(invalid).isNotEqualTo(Error.NONE);
      assertThat(local.current(1).status()).isEqualTo(Status.ROUTE_INVALID);
      assertThat(local.current(2).status()).isEqualTo(Status.ROUTE_INVALID);
      assertThat(result.toString()).doesNotContain("SHH_PRIVATE_INPUT");
    }
  }

  @Test
  void rejectsAnchorsAliasesExplicitTagsAndMergeWithoutBinderBypass() {
    for (String bad : new String[] {
        "legacyApprovalEvents: &all {enabled: true}",
        "legacyApprovalEvents: {enabled: !!bool true}",
        "legacyApprovalEvents: {enabled: true, tenants: {'1': &base {revision: v1}, '2': *base}}",
        "legacyApprovalEvents: {enabled: true, tenants: {'1': {<<: {enabled: true}, revision: v1}}}"
    }) {
      var local = new TenantApprovalRouteRegistry("");
      load(local, bad);
      assertThat(local.current(1).status()).as(bad).isEqualTo(Status.ROUTE_INVALID);
      assertThat(local.current(1).bindings()).isEmpty();
    }
  }

  @Test
  void boundedInputRejectsBytesEventsDepthScalarsAndTenantCollections() {
    assertBudget("x".repeat(TenantApprovalRouteConfigLoader.MAX_BYTES + 1));
    assertBudget("legacyApprovalEvents: {enabled: true, a: " + "x".repeat(513) + "}");
    assertBudget("legacyApprovalEvents: {enabled: true, x: {a: {b: {c: {d: {e: {f: {g: {h: 1}}}}}}}}}");
    assertBudget("legacyApprovalEvents:\n" + "  x: a\n".repeat(25_100));
    StringBuilder tenants = new StringBuilder("legacyApprovalEvents:\n  enabled: true\n  tenants:\n");
    for (int id = 1; id <= 65; id++) tenants.append("    '").append(id).append("': {revision: v1}\n");
    assertThat(load(registry, tenants.toString()).error()).isEqualTo(Error.TENANT_LIMIT);
    assertThat(registry.current(1).status()).isEqualTo(Status.ROUTE_INVALID);
  }

  @Test
  void versionUpdatesAreAtomicAndInvalidUpdatesNeverKeepOldCandidates() {
    replace(oneTenant("v1", "private-11"));
    var old = registry.current(1);
    replace(oneTenant("v1", "private-11"));
    assertThat(registry.current(1)).isEqualTo(old);
    replace(oneTenant("v1", "changed"));
    assertThat(registry.current(1).error()).isEqualTo(Error.REVISION_REUSED);
    assertThat(registry.current(1).bindings()).isEmpty();
    replace(oneTenant("v2", "changed"));
    var next = registry.current(1);
    assertThat(next.revision()).isEqualTo("v2");
    assertThat(next.bindings().get(0).targetRef()).isEqualTo("changed");
    assertThat(old.revision()).isEqualTo("v1");
    assertThat(old.bindings().get(0).targetRef()).isEqualTo("private-11");
    assertThat(next.contentVersion()).isNotEqualTo(old.contentVersion());
    replace(oneTenant("v1", "private-11")); // no ABA revision reuse
    assertThat(registry.current(1).error()).isEqualTo(Error.REVISION_REUSED);
    replace(oneTenant("v2", "changed")); // identical last valid content may be restored
    assertThat(registry.current(1).status()).isEqualTo(Status.CANDIDATES);
    replace(oneTenant("v3", "changed").replace("PRIVATE_IM", "UNSAFE"));
    assertThat(registry.current(1).status()).isEqualTo(Status.ROUTE_INVALID);
    assertThat(registry.current(1).bindings()).isEmpty();
  }

  @Test
  void contentVersionExposesSameRevisionContentChangesAcrossIndependentInstances() {
    var other = new TenantApprovalRouteRegistry("");
    replace(oneTenant("v1", "private-11"));
    load(other, oneTenant("v1", "different"));
    assertThat(registry.current(1).revision()).isEqualTo(other.current(1).revision());
    assertThat(registry.current(1).contentVersion()).isNotEqualTo(other.current(1).contentVersion());
    var same = new TenantApprovalRouteRegistry("");
    load(same, oneTenant("v1", "private-11"));
    assertThat(registry.current(1).contentVersion()).isEqualTo(same.current(1).contentVersion());
  }

  @Test
  void revisionHistoryIsBoundedAndDoesNotEvictOldRevisionsSilently() {
    for (int i = 0; i < TenantApprovalRouteRegistry.MAX_REVISIONS; i++)
      replace(oneTenant("v" + i, "private-11"));
    assertThat(registry.current(1).status()).isEqualTo(Status.CANDIDATES);
    replace(oneTenant("v128", "private-11"));
    assertThat(registry.current(1).error()).isEqualTo(Error.REVISION_LIMIT);
    assertThat(registry.current(1).bindings()).isEmpty();
    replace(oneTenant("v0", "private-11"));
    assertThat(registry.current(1).error()).isEqualTo(Error.REVISION_REUSED);
  }

  @Test
  void publishedValuesDoNotDependOnMutableInputAndCannotBeMutated() {
    byte[] input = oneTenant("v1", "private-11").getBytes(StandardCharsets.UTF_8);
    registry.replace(new ByteArrayInputStream(input));
    var snapshot = registry.current(1);
    Arrays.fill(input, (byte) 'x');
    assertThat(snapshot.bindings().get(0).targetRef()).isEqualTo("private-11");
    assertThat(registry.current(1)).isEqualTo(snapshot);
    assertThatThrownBy(() -> snapshot.bindings().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThat(snapshot.toString()).doesNotContain("private-11", "v1");
    assertThat(snapshot.bindings().get(0).toString()).doesNotContain("private-11");
    var result = load(registry, "legacyApprovalEvents: {enabled: true, tenants: {'1': {revision: ''}}}");
    assertThatThrownBy(() -> result.invalidTenants().clear()).isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void streamErrorsAndMissingFilesClosePreviouslyPublishedRoutes() {
    replace(oneTenant("v1", "private-11"));
    InputStream failed = new InputStream() {
      @Override public int read() throws IOException { throw new IOException("SHH_PRIVATE_INPUT"); }
    };
    var result = registry.replace(failed);
    assertThat(result.error()).isEqualTo(Error.LOAD_FAILED);
    assertThat(result.toString()).doesNotContain("SHH_PRIVATE_INPUT");
    assertThat(registry.current(1).status()).isEqualTo(Status.ROUTE_INVALID);
    assertThat(registry.replaceFromFile(Path.of("relative.yml")).error()).isEqualTo(Error.LOAD_FAILED);
  }

  private void assertBudget(String yaml) {
    assertThat(load(registry, yaml).error()).isEqualTo(Error.INPUT_BUDGET);
    assertThat(registry.current(1).status()).isEqualTo(Status.ROUTE_INVALID);
  }

  private void replace(String yaml) { load(registry, yaml); }
  private static TenantApprovalRouteRegistry.LoadResult load(TenantApprovalRouteRegistry target, String yaml) {
    return target.replace(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
  }

  private static String oneTenant(String revision, String ref) {
    return "legacyApprovalEvents:\n  enabled: true\n  tenants:\n    '1':\n"
        + "      enabled: true\n      revision: " + revision + "\n      users:\n"
        + "        '11': {targetRef: " + ref + ", channel: PRIVATE_IM}\n";
  }

  private static String twoTenants() {
    return "legacyApprovalEvents:\n  enabled: true\n  tenants:\n"
        + "    '1': {enabled: true, revision: v1, users: {'11': {targetRef: shared, channel: PRIVATE_IM}}}\n"
        + "    '2': {enabled: true, revision: v1, users: {'22': {targetRef: shared, channel: PRIVATE_WEBHOOK}}}\n";
  }

  private static String manyUsers(int count) {
    StringBuilder yaml = new StringBuilder("legacyApprovalEvents:\n  enabled: true\n  tenants:\n"
        + "    '1':\n      enabled: true\n      revision: v1\n      users:\n");
    for (int id = 1; id <= count; id++)
      yaml.append("        '").append(id).append("': {targetRef: ref-").append(id)
          .append(", channel: PRIVATE_IM}\n");
    return yaml.append("    '2': {enabled: true, revision: v1, users: {'22': {targetRef: shared, channel: PRIVATE_IM}}}\n").toString();
  }
}
