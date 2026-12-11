package com.gmweb.security;

import com.gmweb.service.LegacyExportArtifactFacts.ArtifactScope;

/** Pure PD-4 coverage over immutable generation facts; tenant validity belongs to RBAC. */
public final class LegacyArtifactScopeCoverage {
  private LegacyArtifactScopeCoverage() {}

  public static boolean covers(String type, String key, ArtifactScope artifact) {
    if (artifact == null || type == null) return false;
    if ("TENANT".equals(type)) return "*".equals(key);
    Long id = canonicalId(key);
    if (id == null) return false;
    // ArtifactScope's constructor already proves all captured parent relations are present
    // and consistent. Match the explicit id only; never infer a missing id from a parent.
    return switch (type) {
      case "GAME" -> id.equals(artifact.scope().gameId());
      case "ENVIRONMENT" -> id.equals(artifact.scope().environmentId());
      case "ZONE" -> id.equals(artifact.scope().zoneId());
      default -> false;
    };
  }

  private static Long canonicalId(String key) {
    if (key == null || key.isEmpty() || key.length() > 19
        || key.charAt(0) < '1' || key.charAt(0) > '9') return null;
    for (int i = 1; i < key.length(); i++) {
      if (key.charAt(i) < '0' || key.charAt(i) > '9') return null;
    }
    try {
      return Long.valueOf(key);
    } catch (NumberFormatException overflow) {
      return null;
    }
  }
}
