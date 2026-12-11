package com.gmweb.service;

import java.net.URI;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/** Validates the small set of JDBC protocols that are actually packaged and supported. */
@Component
public class JdbcUrlPolicy {
  public static final String MYSQL = "MYSQL";
  public static final String H2 = "H2";
  private static final Set<String> SUPPORTED_TYPES = Set.of(MYSQL, H2, "POSTGRESQL", "TIDB", "TIMESCALEDB");
  private static final Pattern CREDENTIAL = Pattern.compile("(?i)(?:user|password|pass|token|secret)\\s*=");
  private static final Pattern DANGEROUS = Pattern.compile("(?i)(?:init|auto_server|trace_level|allowLoadLocalInfile|socketFactory)\\s*=");

  public String normalizeType(String value) {
    String type = value == null || value.isBlank() ? MYSQL : value.trim().toUpperCase(Locale.ROOT);
    if (!SUPPORTED_TYPES.contains(type)) throw new IllegalArgumentException("databaseType is not supported");
    return type;
  }

  public void validate(String databaseType, String url) {
    String type = normalizeType(databaseType);
    if (url == null || url.isBlank() || url.length() > 1000 || CREDENTIAL.matcher(url).find() || DANGEROUS.matcher(url).find()) {
      throw new IllegalArgumentException("databaseUrl is not allowed");
    }
    if (MYSQL.equals(type)) validateMysql(url);
    else if (TIDB.equals(type)) validateMysql(url);
    else if (H2.equals(type)) validateH2(url);
    else validatePostgres(url);
  }

  /** TiDB speaks the MySQL wire protocol; it must still pass MySQL URL safety rules. */
  public static final String TIDB = "TIDB";
  public static final String TIMESCALEDB = "TIMESCALEDB";

  private void validateMysql(String url) {
    if (!url.startsWith("jdbc:mysql://")) throw new IllegalArgumentException("MYSQL requires a jdbc:mysql URL");
    String rest = url.substring("jdbc:mysql://".length());
    int slash = rest.indexOf('/');
    if (slash <= 0 || slash == rest.length() - 1) throw new IllegalArgumentException("MYSQL URL requires host and database");
    String authority = rest.substring(0, slash);
    if (authority.contains("@") || authority.contains(":") && authority.lastIndexOf(':') != authority.indexOf(':')) {
      throw new IllegalArgumentException("MYSQL URL authority is invalid");
    }
    String host = authority;
    int port = 3306;
    int colon = authority.lastIndexOf(':');
    if (colon > 0) {
      host = authority.substring(0, colon);
      try { port = Integer.parseInt(authority.substring(colon + 1)); }
      catch (NumberFormatException e) { throw new IllegalArgumentException("MYSQL port is invalid"); }
    }
    if (!host.matches("[A-Za-z0-9.-]{1,253}") || port < 1 || port > 65535 || host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("::1")) {
      throw new IllegalArgumentException("MYSQL host is not allowed");
    }
    String database = rest.substring(slash + 1).split("\\?", 2)[0];
    if (!database.matches("[A-Za-z0-9_$-]{1,128}")) throw new IllegalArgumentException("MYSQL database is invalid");
    validateQueryOptions(url);
  }

  private void validatePostgres(String url) {
    if (!url.startsWith("jdbc:postgresql://")) throw new IllegalArgumentException("POSTGRESQL requires a jdbc:postgresql URL");
    String rest = url.substring("jdbc:postgresql://".length());
    int slash = rest.indexOf('/');
    if (slash <= 0 || slash == rest.length() - 1) throw new IllegalArgumentException("POSTGRESQL URL requires host and database");
    String authority = rest.substring(0, slash);
    String host = authority; int port = 5432; int colon = authority.lastIndexOf(':');
    if (colon > 0) { host = authority.substring(0, colon); try { port = Integer.parseInt(authority.substring(colon + 1)); } catch (NumberFormatException e) { throw new IllegalArgumentException("POSTGRESQL port is invalid"); } }
    if (!host.matches("[A-Za-z0-9.-]{1,253}") || port < 1 || port > 65535 || host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("::1")) throw new IllegalArgumentException("POSTGRESQL host is not allowed");
    String database = rest.substring(slash + 1).split("\\?", 2)[0];
    if (!database.matches("[A-Za-z0-9_$-]{1,128}")) throw new IllegalArgumentException("POSTGRESQL database is invalid");
    validateQueryOptions(url);
  }

  private void validateH2(String url) {
    if ((!url.startsWith("jdbc:h2:mem:") && !url.startsWith("jdbc:h2:tcp://127.0.0.1:")) || url.contains("..") || url.contains("file:") || url.matches("(?i).*\\bINIT\\s*=.*")) {
      throw new IllegalArgumentException("H2 only allows an in-memory or local TCP URL");
    }
  }

  private void validateQueryOptions(String url) {
    int q = url.indexOf('?');
    if (q < 0) return;
    for (String pair : url.substring(q + 1).split("&")) {
      if (pair.isBlank()) continue;
      String key = pair.split("=", 2)[0];
      if (!Set.of("useSSL", "requireSSL", "connectTimeout", "socketTimeout", "serverTimezone", "characterEncoding").contains(key)) {
        throw new IllegalArgumentException("JDBC option is not allowed");
      }
    }
  }

  public Set<String> supportedTypes() { return SUPPORTED_TYPES; }
}
