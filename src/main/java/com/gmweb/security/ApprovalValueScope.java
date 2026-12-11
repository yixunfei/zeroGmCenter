package com.gmweb.security;

/** Ordered from widest to narrowest for deterministic approval value disclosure. */
public enum ApprovalValueScope {
  TENANT, GAME, ENVIRONMENT, ZONE;

  static boolean tenantWildcard(String type, String key) {
    return TENANT.name().equals(type) && "*".equals(key);
  }

  /** Target IDs are read from the persisted job and its frozen query. */
  public record Target(Long gameId, Long environmentId, Long zoneId) {
    boolean covers(String type, String key) {
      if (tenantWildcard(type, key)) return true;
      if (type == null) return false;
      Long id = switch (type) {
        case "GAME" -> gameId;
        case "ENVIRONMENT" -> environmentId;
        case "ZONE" -> zoneId;
        default -> null;
      };
      return id != null && id > 0 && id.toString().equals(key);
    }
  }
}
