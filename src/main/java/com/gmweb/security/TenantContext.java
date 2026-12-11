package com.gmweb.security;

/**
 * Request-scoped identity and isolation boundary.
 *
 * <p>Every read and write in the platform resolves `tenantId`, and optionally
 * `gameId`/`environmentId`, from this context. Values come from the verified JWT plus
 * validated `X-Game`/`X-Environment` headers, never from a request body.
 */
public final class TenantContext {
  private static final ThreadLocal<Long> CURRENT = new ThreadLocal<>();
  private static final ThreadLocal<Long> GAME = new ThreadLocal<>();
  private static final ThreadLocal<Long> ENVIRONMENT = new ThreadLocal<>();
  private static final ThreadLocal<Long> ZONE = new ThreadLocal<>();
  private static final ThreadLocal<String> TRACE = new ThreadLocal<>();
  private static final ThreadLocal<String> ACTOR = new ThreadLocal<>();

  private TenantContext() {}

  public static void set(Long tenantId) {
    if (tenantId == null) throw new IllegalArgumentException("tenantId is required");
    CURRENT.set(tenantId);
  }

  public static void setGame(Long gameId) { if (gameId == null) GAME.remove(); else GAME.set(gameId); }
  public static void setEnvironment(Long environmentId) { if (environmentId == null) ENVIRONMENT.remove(); else ENVIRONMENT.set(environmentId); }
  public static void setZone(Long zoneId) { if (zoneId == null) ZONE.remove(); else ZONE.set(zoneId); }
  public static void setTrace(String traceId) { if (traceId == null) TRACE.remove(); else TRACE.set(traceId); }
  public static void setActor(String actor) { if (actor == null) ACTOR.remove(); else ACTOR.set(actor); }

  public static Long get() { return CURRENT.get(); }
  public static Long gameId() { return GAME.get(); }
  public static Long environmentId() { return ENVIRONMENT.get(); }
  public static Long zoneId() { return ZONE.get(); }
  public static String traceId() { return TRACE.get(); }
  public static String actor() { return ACTOR.get(); }

  public record Snapshot(Long tenantId, Long gameId, Long environmentId, Long zoneId, String traceId, String actor) {
    public void restore() {
      clear();
      if (tenantId != null) set(tenantId);
      setGame(gameId);
      setEnvironment(environmentId);
      setZone(zoneId);
      setTrace(traceId);
      setActor(actor);
    }
  }

  public static Snapshot snapshot() {
    return new Snapshot(get(), gameId(), environmentId(), zoneId(), traceId(), actor());
  }

  public static long require() {
    Long id = CURRENT.get();
    if (id == null) throw new IllegalStateException("Tenant context is missing");
    return id;
  }

  public static long requireGame() {
    Long id = GAME.get();
    if (id == null) throw new IllegalStateException("Game context is missing");
    return id;
  }

  public static long requireEnvironment() {
    Long id = ENVIRONMENT.get();
    if (id == null) throw new IllegalStateException("Environment context is missing");
    return id;
  }

  public static void clear() {
    CURRENT.remove();
    GAME.remove();
    ENVIRONMENT.remove();
    ZONE.remove();
    TRACE.remove();
    ACTOR.remove();
  }
}
