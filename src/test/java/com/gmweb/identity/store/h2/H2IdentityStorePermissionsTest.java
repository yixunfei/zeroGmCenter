package com.gmweb.identity.store.h2;

import static com.gmweb.identity.store.h2.H2IdentityStoreFixture.*;
import static org.h2.api.ErrorCode.*;
import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class H2IdentityStorePermissionsTest {
  private static final String X = "2be0d1af-32ef-40dc-88a2-7214d9c9f912";
  private static H2IdentityStoreFixture db;

  @BeforeAll static void start() throws Exception {
    db = new H2IdentityStoreFixture(false);
    execute(db.installer, "INSERT INTO tenants(id,tenant_key,name) VALUES (2,'d05-other','Other test tenant')");
  }

  @AfterAll static void stopDatabase() throws Exception {
    if (db != null) db.close();
  }

  @Test void effectiveRightsAndReachableProtectedWritesAreRestricted() throws Exception {
    assertEffectiveRights();
    db.seed(401);
    db.seed(402);
    try (Connection runtime = db.runtime()) {
      runtime.setAutoCommit(false);
      assertEquals(H2IdentityStore.Result.ASSIGNED, new H2IdentityStore().assignFirst(runtime, 1, 401));
      runtime.commit();
      String assigned = incarnation(runtime, 401);
      assertNotNull(assigned);
      int baseline = scalar(runtime, "SELECT COUNT(*) FROM " + REGISTRY);
      verifyDirectInserts(runtime, BINDING, "(user_id,tenant_id,incarnation)", "402,1,", "", "401,1,", assigned);
      verifyDirectInserts(runtime, REGISTRY, "(incarnation,tenant_id)", "", ",1", "", assigned);
      guardDenied(runtime, "direct binding with missing user",
          "INSERT INTO " + BINDING + "(user_id,tenant_id,incarnation) VALUES (99999,1,'" + X + "')");

      verifyMutationRights(runtime);
      verifyLegacyWrites(runtime);
      runtime.commit();
      try (Connection observer = db.runtime()) {
        assertEquals(baseline, scalar(observer, "SELECT COUNT(*) FROM " + REGISTRY));
        assertEquals(1, bindings(observer, 401));
        assertTrue(assigned.equals(incarnation(observer, 401)));
        assertEquals(0, bindings(observer, 402));
        assertEquals(0, bindings(observer, 403));
        assertEquals(2, scalar(observer, "SELECT COUNT(*) FROM users WHERE id IN (401,402) AND tenant_id=1"));
        assertEquals(1, scalar(observer, "SELECT COUNT(*) FROM users WHERE id=403 AND username='d05-ignore-ok'"));
        assertEquals(1, scalar(observer, "SELECT COUNT(*) FROM users WHERE id=401 "
            + "AND password='d05-update' AND failed_login_attempts=2 AND permission_version=3"));
      }
    }
    System.out.println("D05 H2 permissions: runtime grants only, PUBLIC and inherited grants absent; legacy multirow/ordinary update committed without registration");
  }

  @Test void missingRegistryInsertPrivilegeDoesNotLeaveAUsableAssignment() throws Exception {
    String account = "d05_missing_registry_insert";
    String password = UUID.randomUUID().toString();
    db.createUser(account, password);
    db.grantRuntime(account);
    db.seed(410);
    int before = scalar(db.installer, "SELECT COUNT(*) FROM " + REGISTRY);
    try (Connection runtime = db.connect(account, password)) {
      runtime.setAutoCommit(false);
      assertEquals("45000", assertThrows(SQLException.class,
          () -> new H2IdentityStore().assignFirst(runtime, 1, 410)).getSQLState());
      runtime.commit();
    }
    try (Connection observer = db.runtime()) {
      assertEquals(1, scalar(observer, "SELECT COUNT(*) FROM users WHERE id=410"));
      assertEquals(0, bindings(observer, 410));
      assertEquals(before, scalar(observer, "SELECT COUNT(*) FROM " + REGISTRY));
    }
    System.out.println("D05 H2 missing registry INSERT: production assignment failed; commit left no binding or registry");
  }

  private void assertEffectiveRights() throws SQLException {
    assertEquals(1, scalar(db.installer,
        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.USERS WHERE USER_NAME='D05_RUNTIME' AND NOT IS_ADMIN"));
    Map<String, Set<String>> rights = new HashMap<>();
    try (var statement = db.installer.createStatement(); var rows = statement.executeQuery("""
        SELECT GRANTEE, GRANTEDROLE, TABLE_SCHEMA, TABLE_NAME, RIGHTS FROM INFORMATION_SCHEMA.RIGHTS
        WHERE GRANTEE IN ('PUBLIC','D05_RUNTIME')
        """)) {
      while (rows.next()) {
        assertEquals("D05_RUNTIME", rows.getString("GRANTEE"));
        assertNull(rows.getString("GRANTEDROLE"), "runtime must have no role inheritance");
        assertEquals("PUBLIC", rows.getString("TABLE_SCHEMA"));
        assertNull(rights.put(rows.getString("TABLE_NAME"), Set.of(rows.getString("RIGHTS").replace(" ", "").split(","))));
      }
    }
    assertEquals(Map.of("USERS", Set.of("SELECT", "INSERT", "UPDATE"),
        BINDING.toUpperCase(Locale.ROOT), Set.of("SELECT", "INSERT"),
        REGISTRY.toUpperCase(Locale.ROOT), Set.of("SELECT", "INSERT")), rights);
    try (var statement = db.installer.createStatement(); var routines = statement.executeQuery("""
        SELECT ROUTINE_NAME, EXTERNAL_NAME, IS_DETERMINISTIC FROM INFORMATION_SCHEMA.ROUTINES
        WHERE ROUTINE_SCHEMA='PUBLIC'
        """)) {
      assertTrue(routines.next(), "V97 player digest routine is missing");
      assertEquals("GM_PLAYER_TARGET_DIGEST", routines.getString("ROUTINE_NAME"));
      assertEquals("com.gmweb.service.PlayerOperationTarget.fromRequest", routines.getString("EXTERNAL_NAME"));
      assertEquals("YES", routines.getString("IS_DETERMINISTIC"));
      assertFalse(routines.next(), "unexpected SQL-callable routine in PUBLIC");
    }
  }

  private static void verifyDirectInserts(Connection runtime, String table, String columns,
      String before, String after, String conflictBefore, String assigned) throws SQLException {
    String target = table + columns;
    String row = before + "'" + X + "'" + after;
    String existing = conflictBefore + "'" + assigned + "'" + after;
    String values = "INSERT INTO " + target + " VALUES (" + before;
    String end = after + ")";
    guardDenied(runtime, "direct", values + "'" + X + "'" + end);
    guardDenied(runtime, "explicit NULL", values + "NULL" + end);
    guardedParameter(runtime, "raw trailing space", values + "?" + end);
    guardedParameter(runtime, "CAST parameter", values + "CAST(? AS VARCHAR(36))" + end);
    guardedParameter(runtime, "nested scalar query", values + "(SELECT CAST(? AS VARCHAR(36)))" + end);
    guardedParameter(runtime, "zero source",
        "INSERT INTO " + target + " SELECT " + before + "CAST(? AS VARCHAR(36))" + after + " WHERE FALSE");
    guardDenied(runtime, "multirow", "INSERT INTO " + target + " VALUES (" + existing + "),(" + row + ")");
    guardDenied(runtime, "IGNORE multirow", "INSERT IGNORE INTO " + target + " VALUES (" + existing + "),(" + row + ")");
    guardDenied(runtime, "upsert", "INSERT INTO " + target + " VALUES (" + existing
        + ") ON DUPLICATE KEY UPDATE incarnation=VALUES(incarnation)");
    privilegeDenied(runtime, "REPLACE INTO " + target + " VALUES (" + existing + ")");
    privilegeDenied(runtime, "MERGE INTO " + target + " VALUES (" + row + ")");
    String merge = "MERGE INTO " + table + " t USING (SELECT '" + X + "' AS val";
    String mergeWrite = ") s ON t.incarnation=s.val WHEN NOT MATCHED THEN INSERT " + columns
        + " VALUES (" + before + "s.val" + after + ")";
    guardDenied(runtime, "MERGE USING insert", merge + mergeWrite);
    guardDenied(runtime, "MERGE USING zero source", merge + " WHERE FALSE" + mergeWrite);
    System.out.printf("D05 H2 %s: raw/CAST/nested/zero/multirow/IGNORE/upsert/MERGE USING 45000; REPLACE/MERGE 90096%n", table);
  }

  private static void verifyMutationRights(Connection runtime) {
    for (String table : List.of(BINDING, REGISTRY)) {
      for (String value : List.of("incarnation", "NULL", "'" + X + "'")) {
        privilegeDenied(runtime, "UPDATE " + table + " SET incarnation=" + value);
      }
      privilegeDenied(runtime, "DELETE FROM " + table);
    }
    privilegeDenied(runtime, "TRUNCATE TABLE " + BINDING);
    assertEquals(CANNOT_TRUNCATE_1, assertThrows(SQLException.class,
        () -> execute(runtime, "TRUNCATE TABLE " + REGISTRY)).getErrorCode(), "registry is an FK parent");
    privilegeDenied(runtime, "DELETE FROM users WHERE id=401");
    privilegeDenied(runtime, "DROP TRIGGER gm_identity_binding_stmt");
    privilegeDenied(runtime, "CREATE ALIAS d05_forbidden FOR 'java.lang.System.nanoTime'");
    privilegeDenied(runtime, "SET REFERENTIAL_INTEGRITY FALSE");
    privilegeDenied(runtime, "ALTER TABLE " + BINDING + " SET REFERENTIAL_INTEGRITY FALSE");
    assertEquals(FUNCTION_NOT_FOUND_1, assertThrows(SQLException.class,
        () -> execute(runtime, "CALL gm_identity_assign_first(1,401)")).getErrorCode());
    for (int user : List.of(401, 402)) {
      guardDenied(runtime, "user id change", "UPDATE users SET id=id+1000 WHERE id=" + user);
      guardDenied(runtime, "user tenant change", "UPDATE users SET tenant_id=2 WHERE id=" + user);
    }
    System.out.println("D05 H2 mutation rights: identity updates/deletes, binding truncate and object controls denied; registry truncate blocked by FK (90106); no SQL assignment alias");
  }

  private static void verifyLegacyWrites(Connection runtime) throws SQLException {
    execute(runtime, INSERT_USER.replace("INSERT INTO", "INSERT IGNORE INTO")
        + "(401,'d05-ignore-conflict','fixture','OPERATOR',TRUE,1),"
        + "(403,'d05-ignore-ok','fixture','OPERATOR',TRUE,1)");
    execute(runtime, "UPDATE users SET password='d05-update', failed_login_attempts=2, permission_version=3 WHERE id=401");
    assertEquals(DUPLICATE_KEY_1, assertThrows(SQLException.class,
        () -> execute(runtime, INSERT_USER + "(404,'d05-ignore-ok','fixture','OPERATOR',TRUE,1)")).getErrorCode());
    assertEquals(REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1, assertThrows(SQLException.class,
        () -> execute(runtime, INSERT_USER + "(404,'d05-bad-tenant','fixture','OPERATOR',TRUE,99999)")).getErrorCode());
    assertEquals(COLUMN_NOT_FOUND_1, assertThrows(SQLException.class,
        () -> execute(runtime, "INSERT INTO users(id,username,password,role,enabled,tenant_id,business_incarnation)"
            + " VALUES (404,'d05-ignore-ok','fixture','OPERATOR',TRUE,99999,'" + X + "')")).getErrorCode());
    assertEquals(0, scalar(runtime, "SELECT COUNT(*) FROM users WHERE id=404"));
    System.out.println("D05 H2 legacy creation: duplicate username 23505, FK 23506, combined users identity column absent 42122");
  }

  private static void guardDenied(Connection runtime, String label, String sql) {
    assertEquals("45000", assertThrows(SQLException.class, () -> execute(runtime, sql), label).getSQLState(), label);
  }

  private static void guardedParameter(Connection runtime, String label, String sql) throws SQLException {
    try (var statement = runtime.prepareStatement(sql)) {
      statement.setString(1, X + " ");
      assertEquals("45000", assertThrows(SQLException.class, statement::execute, label).getSQLState(), label);
    }
  }

  private static void privilegeDenied(Connection runtime, String sql) {
    int error = assertThrows(SQLException.class, () -> execute(runtime, sql)).getErrorCode();
    assertTrue(error == NOT_ENOUGH_RIGHTS_FOR_1 || error == ADMIN_RIGHTS_REQUIRED, "permission code=" + error);
  }
}
